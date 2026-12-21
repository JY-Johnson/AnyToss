package link.core;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongConsumer;

/** The WebView may request a check, download or install, never a URL, digest or local path. */
public final class Updates implements Closeable {
    static final String RELEASES="https://github.com/JY-Johnson/AnyToss/releases/";
    static final String LATEST=RELEASES+"latest/download/anytoss.json";
    public record Asset(String version,int build,String notes,String file,long bytes,String hash) {
        String url(){return RELEASES+"download/v"+version+"/"+file;}
    }
    public interface Installer { void open(Path file,Asset asset) throws Exception; }
    interface Source { InputStream open(String url) throws IOException; }
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Path dir;
    private final boolean android;
    private final Client client;
    private final Installer installer;
    private final Source source;
    private final PublicKey key;
    private final String version;
    private final int build;
    private Asset asset;
    private boolean busy;
    private volatile boolean closed;
    private String phase="idle",message="";

    private static byte[] resource(String name) throws IOException {
        try(InputStream in=Updates.class.getResourceAsStream("/"+name)){
            if(in==null)throw new IOException("Missing "+name);
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            copy(in,bytes,4096,n->{});
            return bytes.toByteArray();
        }
    }
    static PublicKey publicKey() throws Exception {
        byte[] data=Base64.getDecoder().decode(resource("anytoss-update.pub"));
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(data));
    }
    public static Updates create(Path cache,boolean android,Client client,Installer installer) {
        try{
            Properties props=new Properties();
            props.load(new ByteArrayInputStream(resource("anytoss-version.properties")));
            return new Updates(cache.resolve("updates"),android,client,installer,Updates::open,
                    publicKey(),props.getProperty("version"),Integer.parseInt(props.getProperty("build")));
        }catch(Exception e){throw new IllegalStateException("更新配置缺失",e);}
    }
    Updates(Path dir,boolean android,Client client,Installer installer,Source source,PublicKey key,String version,int build){
        this.dir=dir;this.android=android;this.client=client;this.installer=installer;
        this.source=source;this.key=key;this.version=version;this.build=build;
    }

    static void checkUrl(URL url) throws IOException {
        String host=url.getHost();
        if(!"https".equals(url.getProtocol())||url.getUserInfo()!=null||(url.getPort()!=-1&&url.getPort()!=443)
                ||!("github.com".equals(host)||"release-assets.githubusercontent.com".equals(host)
                ||"objects.githubusercontent.com".equals(host)||"github-releases.githubusercontent.com".equals(host)))
            throw new IOException("非 GitHub 下载地址");
    }
    static InputStream open(String address) throws IOException {
        URL url=new URL(address);
        for(int i=0;i<5;i++){
            checkUrl(url);
            HttpURLConnection conn=(HttpURLConnection)url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(12000);conn.setReadTimeout(30000);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent","AnyToss-Updater");
            conn.setRequestProperty("Accept-Encoding","identity");
            try{
                int code=conn.getResponseCode();
                if(code==200)return new FilterInputStream(conn.getInputStream()){
                    @Override public void close() throws IOException {try{super.close();}finally{conn.disconnect();}}
                };
                String location=conn.getHeaderField("Location");
                if(code<300||code>=400||location==null)throw new IOException("GitHub HTTP "+code);
                url=new URL(url,location);
                conn.disconnect();
            }catch(IOException e){conn.disconnect();throw e;}
        }
        throw new IOException("重定向过多");
    }

    static Asset parse(byte[] envelope,PublicKey key,boolean android) throws Exception {
        JsonObject signed=JsonParser.parseString(new String(envelope,StandardCharsets.UTF_8)).getAsJsonObject();
        byte[] payload=Base64.getDecoder().decode(signed.get("payload").getAsString());
        Signature signature=Signature.getInstance("SHA256withECDSA");
        signature.initVerify(key);signature.update(payload);
        if(!signature.verify(Base64.getDecoder().decode(signed.get("signature").getAsString())))
            throw new SignatureException("更新签名不匹配");
        JsonObject info=JsonParser.parseString(new String(payload,StandardCharsets.UTF_8)).getAsJsonObject();
        if(!"AnyToss/1".equals(info.get("schema").getAsString()))throw new IOException("未知格式");
        String version=info.get("version").getAsString();
        int build=info.get("build").getAsInt();
        String notes=info.get("notes").getAsString();
        JsonObject platform=info.getAsJsonObject(android?"android":"windows");
        long bytes=platform.get("bytes").getAsLong();
        String hash=platform.get("sha256").getAsString();
        if(!version.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}")||build<1||notes.length()>2048
                ||bytes<1||bytes>512L*1024*1024||!hash.matches("[0-9a-f]{64}"))
            throw new IOException("无效更新清单");
        return new Asset(version,build,notes,"AnyToss-"+version+(android?".apk":"-Windows-x64.zip"),bytes,hash);
    }
    static boolean newer(Asset asset,String current,int currentBuild){
        if(asset.build()<=currentBuild)return false;
        String[] a=asset.version().split("\\."),b=current.split("\\.");
        for(int i=0;i<3;i++){
            int cmp=Integer.compare(Integer.parseInt(a[i]),Integer.parseInt(b[i]));
            if(cmp!=0)return cmp>0;
        }
        return false;
    }
    static String copy(InputStream in,OutputStream out,long limit,LongConsumer progress) throws IOException {
        MessageDigest digest=Transfer.digest();
        byte[] buffer=new byte[65536];
        long total=0;
        for(int n;(n=in.read(buffer))!=-1;){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            total+=n;
            if(total>limit)throw new IOException("超过声明大小");
            if(out!=null)out.write(buffer,0,n);
            digest.update(buffer,0,n);
            progress.accept(total);
        }
        return Transfer.hex(digest.digest());
    }
    private boolean verified(Path file) throws IOException {
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)!=asset.bytes())return false;
        try(InputStream in=Files.newInputStream(file)){
            return asset.hash().equals(copy(in,null,asset.bytes(),n->{}));
        }
    }
    private void download() throws IOException {
        state("downloading","正在从 GitHub 下载");
        Files.createDirectories(dir);
        Path temp=Files.createTempFile(dir,"update-",".part");
        try{
            String hash;
            long[] last={0};
            try(InputStream in=source.open(asset.url());OutputStream out=Files.newOutputStream(temp)){
                hash=copy(in,out,asset.bytes(),count->{
                    long now=System.nanoTime();
                    if(now-last[0]>250_000_000L){
                        last[0]=now;
                        client.event("updateProgress","bytes",count,"total",asset.bytes());
                    }
                });
            }
            if(!hash.equals(asset.hash())||Files.size(temp)!=asset.bytes())throw new IOException("下载校验失败");
            Files.move(temp,dir.resolve(asset.file()),StandardCopyOption.REPLACE_EXISTING);
            state("ready","更新包已验证，可以安装");
        }finally{Files.deleteIfExists(temp);}
    }
    private void check(boolean autoDownload) throws Exception {
        asset=null;
        state("checking","正在检查 GitHub Releases");
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        try(InputStream in=source.open(LATEST)){copy(in,data,32768,n->{});}
        Asset next=parse(data.toByteArray(),key,android);
        if(!newer(next,version,build)){state("current","当前已是最新版");return;}
        asset=next;
        if(verified(dir.resolve(asset.file())))state("ready","更新包已验证，可以安装");
        else if(autoDownload)download();
        else state("available","发现新版本");
    }
    private synchronized void state(String phase,String message){
        this.phase=phase;this.message=message;
        if(!phase.equals("checking")&&!phase.equals("downloading")&&!phase.equals("verifying"))busy=false;
        publish();
    }
    private void publish(){
        if(!closed)client.event("update","phase",phase,"text",message,"current",version,
                "version",asset==null?"":asset.version(),"notes",asset==null?"":asset.notes(),
                "bytes",asset==null?0:asset.bytes());
    }
    public synchronized void handle(JsonObject m){
        String cmd=m.get("cmd").getAsString();
        if(closed)return;
        if(cmd.equals("updateStatus")){publish();return;}
        if(busy)return;
        if(!cmd.equals("updateCheck")&&asset==null)return;
        if(cmd.equals("updateInstall")&&!phase.equals("ready"))return;
        if(!cmd.equals("updateCheck")&&!cmd.equals("updateDownload")&&!cmd.equals("updateInstall"))return;
        busy=true;
        worker.execute(()->{
            try{
                switch(cmd){
                    case "updateCheck" -> check(m.has("autoDownload")&&m.get("autoDownload").getAsBoolean());
                    case "updateDownload" -> download();
                    case "updateInstall" -> {
                        state("verifying","正在重新校验安装包");
                        Path path=dir.resolve(asset.file());
                        if(!verified(path))throw new IOException("校验失败");
                        if(!closed)installer.open(path,asset);
                        state("ready","已校验，取消安装后可再次安装");
                    }
                }
            }catch(Exception e){
                if(!closed)state("failed",asset!=null?"下载或校验失败，请重新检查更新":
                        e instanceof GeneralSecurityException?"更新签名无效，已阻止更新":"无法获取有效版本信息，请稍后重试");
            }
        });
    }
    @Override public synchronized void close(){closed=true;worker.shutdownNow();}
}
