package link.core;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.function.Consumer;

import static link.core.Transfer.*;
import link.core.Transfer.Observer;

/** A foreground, single-use session. Closing it interrupts accept/read/write. */
public final class Lan implements Closeable {
    public static final int PORT = 43821;
    private static final int WAIT_MS = 120_000;
    private static final String V3="anytoss/3";
    private static final int PAIR=0x444c0301, FILES=0x444c0302, SHARE=0x444c0303, LIVE=0x444c0304;
    public interface Exchange {
        void run(DataInputStream in,DataOutputStream out,String peer) throws IOException;
    }
    interface Tunnel {
        Socket join(String endpoint,String room,boolean receiver,Consumer<Socket> register) throws IOException;
    }
    private Exchange exchange;
    private Exchange liveHandler;
    private Tunnel tunnel=Relay::join;
    Lan exchange(Exchange value){exchange=value;return this;}
    Lan live(Exchange value){liveHandler=value;return this;}
    Lan tunnel(Tunnel value){tunnel=value==null?Relay::join:value;return this;}
    private final List<Closeable> resources = new ArrayList<>();
    private boolean closed;
    Lan child() throws IOException{return track(new Lan());}

    private synchronized <T extends Closeable> T track(T resource) throws IOException {
        if (closed) {
            resource.close();
            throw new IOException("会话已结束");
        }
        resources.add(resource);
        return resource;
    }

    @Override public synchronized void close() {
        closed = true;
        for (Closeable c : resources) {
            // JSSE may otherwise wait for the full read timeout for peer close_notify.
            if (c instanceof SSLSocket s) {
                try { s.setSoTimeout(500); } catch (IOException ignored) {}
            }
            try { c.close(); } catch (IOException ignored) {}
        }
        resources.clear();
    }

    public static InetAddress address(String host) throws IOException {
        if (!host.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}"))
            throw new IOException("请输入局域网 IPv4 地址");
        String[] parts = host.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            int n = Integer.parseInt(parts[i]);
            if (n > 255) throw new IOException("IPv4 地址无效");
            bytes[i] = (byte) n;
        }
        InetAddress addr = InetAddress.getByAddress(bytes);
        if (!local(addr)) throw new IOException("仅支持私有 IPv4 地址或回环地址");
        return addr;
    }

    private static boolean local(InetAddress addr) {
        return addr instanceof Inet4Address && (addr.isSiteLocalAddress() || addr.isLoopbackAddress());
    }

    private static volatile Consumer<Socket> lanSocketBinder = s -> {};
    public static void setLanSocketBinder(Consumer<Socket> binder) {
        lanSocketBinder = binder == null ? s -> {} : binder;
    }

    public static List<String> interfaces() throws SocketException {
        List<String> list = new ArrayList<>();
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            try {
                if (!nic.isUp() || nic.isLoopback() || nic.isPointToPoint()) continue;
                String name = (nic.getName() + " " + nic.getDisplayName()).toLowerCase(Locale.ROOT);
                if (name.contains("clash") || name.contains("tun") || name.contains("tap")
                        || name.contains("rmnet") || name.contains("ccmni") || name.contains("pdp") || name.contains("dummy"))
                    continue;
                for (InetAddress ip : Collections.list(nic.getInetAddresses())) {
                    if (local(ip) && !ip.isLoopbackAddress()) list.add(ip.getHostAddress());
                }
            } catch (SocketException ignored) {}
        }
        return list;
    }

    private static String pin(X509Certificate cert) throws CertificateException {
        return hex(digest().digest(cert.getEncoded()));
    }

    public record Identity(SSLContext context, String fingerprint,KeyManager[] managers) {
        public String pin() { return fingerprint.substring(0,16); }
    }

    public static Identity identity(KeyStore keys, String alias, char[] password) throws GeneralSecurityException {
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, password);
        SSLContext tls = SSLContext.getInstance("TLS");
        // The TLS handshake proves possession. A previously unseen certificate has no permissions.
        X509TrustManager incoming=new X509TrustManager(){
            public void checkClientTrusted(X509Certificate[] chain,String type) throws CertificateException {
                if(chain==null||chain.length==0)throw new CertificateException("缺少设备证书");
                chain[0].checkValidity();
            }
            public void checkServerTrusted(X509Certificate[] chain,String type) throws CertificateException {
                throw new CertificateException("仅供接收");
            }
            public X509Certificate[] getAcceptedIssuers(){return new X509Certificate[0];}
        };
        KeyManager[] managers=km.getKeyManagers();
        tls.init(managers, new TrustManager[]{incoming}, null);
        return new Identity(tls, pin((X509Certificate) keys.getCertificate(alias)),managers);
    }

    private static SSLContext client(String code, Identity identity) throws GeneralSecurityException, IOException {
        String expected = code.replace(" ", "").replace("-", "").toLowerCase(Locale.ROOT);
        if (!expected.matches("[0-9a-f]{16}|[0-9a-f]{64}")) throw new IOException("请输入接收端显示的 16 位指纹");
        X509TrustManager trust = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("不支持客户端证书");
            }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0 || !pin(chain[0]).startsWith(expected))
                    throw new CertificateException("接收端证书指纹不匹配");
            }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(identity==null?null:identity.managers(), new TrustManager[]{trust}, null);
        return tls;
    }

    private static boolean handshake(SSLSocket socket,boolean modern) throws IOException {
        List<String> protocols = new ArrayList<>(Arrays.asList(socket.getSupportedProtocols()));
        protocols.retainAll(Arrays.asList("TLSv1.3", "TLSv1.2"));
        socket.setEnabledProtocols(protocols.toArray(new String[0]));
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15_000);
        if(modern)try{
            SSLParameters params=socket.getSSLParameters();
            params.setApplicationProtocols(new String[]{V3});
            socket.setSSLParameters(params);
        }catch(NoSuchMethodError|UnsupportedOperationException oldProvider){modern=false;}
        socket.startHandshake();
        socket.setSoTimeout(WAIT_MS);
        return modern&&V3.equals(socket.getApplicationProtocol());
    }

    public Result send(String host, int port, String code, String name, Source source,
                       Consumer<String> status) throws IOException, GeneralSecurityException {
        return sendFiles(host, port, code, Collections.singletonList(new Item(name, source)), status::accept);
    }

    public Result sendFiles(String host, int port, String code, List<Item> items, Observer status)
            throws IOException, GeneralSecurityException {
        return connect(host,port,code,items,status,null,"",false);
    }

    public Result pullFiles(String host,int port,String code,Identity identity,String name,
                            Exchange action,Observer status) throws IOException,GeneralSecurityException {
        return exchange(action).connect(host,port,code,Collections.emptyList(),status,identity,name,false);
    }

    void connectLive(String host,int port,String code,Identity identity,String name,
                     Observer status,Exchange live) throws IOException,GeneralSecurityException {
        InetAddress ip=address(host);
        SSLContext context=client(code,identity);
        status.accept("正在建立实时协同连接");
        Socket tcp=track(new Socket());
        if(!ip.isLoopbackAddress())lanSocketBinder.accept(tcp);
        tcp.connect(new InetSocketAddress(ip,port),8000);
        SSLSocket socket=track((SSLSocket)context.getSocketFactory().createSocket(tcp,host,port,true));
        boolean modern=handshake(socket,true);
        if(!modern)throw new IOException("对端不支持实时协同，请升级客户端");
        String remote=pin((X509Certificate)socket.getSession().getPeerCertificates()[0]);
        status.verified(remote);
        socket.setSoTimeout(1_000);
        DataInputStream in=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        DataOutputStream out=new DataOutputStream(socket.getOutputStream());
        out.writeInt(LIVE);
        out.writeUTF(Nearby.label(name));
        out.flush();
        if(in.readUnsignedByte()!=ACCEPT)throw new IOException("对方未配对或拒绝实时协同");
        live.run(in,out,remote);
    }

    Result connect(String host,int port,String code,List<Item> items,Observer status,
                   Identity identity,String name,boolean pairing) throws IOException,GeneralSecurityException {
        if (!pairing&&exchange==null&&(items.isEmpty() || items.size() > MAX_ITEMS)) throw new IOException("每批可发送 1 至 100 项");
        InetAddress ip = address(host);
        SSLContext context = client(code,identity);
        for (Item item : items) checkName(item.name());
        Offer offer=null;
        if(!pairing&&exchange==null){
            status.item(items.get(0).name(), 1, items.size());
            status.accept("正在读取源文件并计算 SHA-256");
            offer = inspect(items.get(0).name(), items.get(0).source());
        }
        status.accept("正在连接并核对接收端指纹");
        Socket tcp = track(new Socket());
        if(!ip.isLoopbackAddress())lanSocketBinder.accept(tcp);
        tcp.connect(new InetSocketAddress(ip, port), 8000);
        SSLSocket socket = track((SSLSocket) context.getSocketFactory().createSocket(tcp, host, port, true));
        boolean modern=handshake(socket,identity!=null);
        String remote=pin((X509Certificate)socket.getSession().getPeerCertificates()[0]);
        status.verified(remote);
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        if(modern){
            if(socket.getSession().getLocalCertificates()==null)throw new IOException("无法提供本机身份，请检查设备证书");
            out.writeInt(pairing?PAIR:exchange==null?FILES:SHARE);
            out.writeUTF(Nearby.label(name));
            if(exchange!=null){
                exchange.run(in,out,remote);return null;
            }
            if(pairing){
                out.flush();
                status.accept("等待对方核对本机指纹");
                if(in.readUnsignedByte()!=ACCEPT)throw new IOException("对方未同意配对");
                String label=Nearby.label(in.readUTF());
                status.paired(host,remote,label);
                return null;
            }
            out.writeInt(items.size());
        }else if(pairing||exchange!=null){
            throw new IOException("对端不支持配对或协同，请使用新版客户端");
        }else if (items.size() > 1) {
            out.writeInt(BATCH);
            out.writeInt(items.size());
        }
        Result result = null;
        for (int i=0; i<items.size(); i++) {
            Item item = items.get(i);
            if (i>0) {
                status.item(item.name(), i+1, items.size());
                status.accept("正在计算 SHA-256");
                offer = inspect(item.name(), item.source());
            }
            result = Transfer.send(in, out, offer, item.source(), status,modern);
            status.result(result);
            if (result.state() != State.DELIVERED) break;
        }
        return result;
    }

    public record Invitation(String host, int port, String code) {}

    public Result receive(String host, int port, Identity identity, Path inbox, Consumer<Invitation> ready,
                          Approval approval, Consumer<String> status) throws IOException {
        return receiveFiles(host, port, identity, inbox, ready, approval, status::accept);
    }

    public Result receiveFiles(String host, int port, Identity identity, Path inbox, Consumer<Invitation> ready,
                          Approval approval, Observer status) throws IOException {
        return listen(host,port,identity,inbox,ready,approval,status,"",WAIT_MS);
    }

    /** Handles a single already-accepted TLS socket (used by both one-shot listen and always-on foreground server). */
    Result handleAccepted(SSLSocket socket,Path inbox,Approval approval,Observer status,String label) throws IOException {
        if (!local(socket.getInetAddress())) throw new IOException("仅接受私网或回环地址");
        if(!label.isEmpty())socket.setWantClientAuth(true);
        boolean modern=handshake(socket,!label.isEmpty());
        socket.setSoTimeout(15_000);
        String address=socket.getInetAddress().getHostAddress();
        status.accept("请求来源 " + address + (modern?"":"（身份未认证）"));
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        final int count;
        String fingerprint=null;
        if(modern){
            try{fingerprint=pin((X509Certificate)socket.getSession().getPeerCertificates()[0]);}
            catch(CertificateException|SSLPeerUnverifiedException e){throw new IOException("对端未提供有效身份",e);}
            int kind=in.readInt();
            String name=Nearby.label(in.readUTF());
            status.sender(address,fingerprint,name);
            if(kind==SHARE&&exchange!=null){
                socket.setSoTimeout(WAIT_MS);
                exchange.run(in,out,fingerprint);
                return null;
            }
            if(kind==LIVE&&liveHandler!=null){
                socket.setSoTimeout(1_000);
                liveHandler.run(in,out,fingerprint);
                return null;
            }
            if(kind==PAIR){
                boolean accepted=status.confirmPair(address,fingerprint,name);
                out.writeByte(accepted?ACCEPT:REFUSE);
                if(accepted)out.writeUTF(label);
                out.flush();
                if(accepted)status.paired(address,fingerprint,name);
                else status.accept("已拒绝配对");
                return null;
            }
            if(kind!=FILES)throw new IOException("未知任务");
            count=in.readInt();
        }else{
            in.mark(4);
            if (in.readInt() == BATCH) count = in.readInt();
            else { in.reset(); count = 1; }
        }
        if (count < 1 || count > MAX_ITEMS) throw new IOException("批次大小无效");
        Result result = null;
        for (int i=1; i<=count; i++) {
            final int index = i;
            result = Transfer.receive(in, out, inbox, offer -> {
                status.item(offer.name(), index, count);
                boolean accept = approval.allow(offer);
                socket.setSoTimeout(WAIT_MS);
                return accept;
            }, status, fingerprint);
            status.result(result);
            if (result.state() != State.SAVED) break;
        }
        return result;
    }

    Result listen(String host,int port,Identity identity,Path inbox,Consumer<Invitation> ready,
                  Approval approval,Observer status,String label,int timeout) throws IOException {
        SSLServerSocket server = track((SSLServerSocket) identity.context().getServerSocketFactory()
                .createServerSocket(port, 1, address(host)));
        server.setSoTimeout(timeout);
        ready.accept(new Invitation(host, server.getLocalPort(), identity.pin()));
        SSLSocket socket = track((SSLSocket) server.accept());
        server.close();
        return handleAccepted(socket, inbox, approval, status, label);
    }

    Result relaySend(String endpoint,String room,String code,List<Item> items,Observer status,
                     Identity identity,String name) throws IOException,GeneralSecurityException {
        if(exchange==null&&(items.isEmpty()||items.size()>MAX_ITEMS))throw new IOException("每批可发送 1 至 100 项");
        if(identity==null)throw new IOException("缺少本机身份");
        SSLContext context=client(code,identity);
        for(Item item:items)checkName(item.name());
        Offer offer=null;
        if(exchange==null){
            status.item(items.get(0).name(),1,items.size());
            status.accept("正在读取源文件并计算 SHA-256");
            offer=inspect(items.get(0).name(),items.get(0).source());
        }
        status.accept("正在通过中继等待接收端加入房间");
        Socket outer=track(tunnel.join(endpoint,room,false,s->{
            try{track(s);}catch(IOException ignored){}
        }));
        status.accept("已加入房间，正在进行端到端加密认证");
        SSLSocket socket=track((SSLSocket)context.getSocketFactory().createSocket(outer,"anytoss.peer",PORT,true));
        boolean modern=handshake(socket,true);
        if(!modern)throw new IOException("对端不支持中继端到端加密");
        String remote=pin((X509Certificate)socket.getSession().getPeerCertificates()[0]);
        status.verified(remote);
        DataInputStream in=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        DataOutputStream out=new DataOutputStream(socket.getOutputStream());
        if(socket.getSession().getLocalCertificates()==null)throw new IOException("无法提供本机身份，请检查设备证书");
        out.writeInt(exchange!=null?SHARE:FILES);
        out.writeUTF(Nearby.label(name));
        if(exchange!=null){
            exchange.run(in,out,remote);
            return null;
        }
        out.writeInt(items.size());
        Result result=null;
        for(int i=0;i<items.size();i++){
            Item item=items.get(i);
            if(i>0){
                status.item(item.name(),i+1,items.size());
                status.accept("正在计算 SHA-256");
                offer=inspect(item.name(),item.source());
            }
            result=Transfer.send(in,out,offer,item.source(),status,true);
            status.result(result);
            if(result.state()!=State.DELIVERED)break;
        }
        return result;
    }

    Result relayReceive(String endpoint,String room,String expectedPin,Identity identity,Path inbox,
                        Approval approval,Observer status,String label) throws IOException {
        String expected=expectedPin==null?"":expectedPin.replace(" ","").replace("-","").toLowerCase(Locale.ROOT);
        if(!expected.matches("[0-9a-f]{64}"))throw new IOException("跨网接收仅支持已配对设备");
        status.accept("正在通过中继等待发送端加入房间");
        Socket outer=track(tunnel.join(endpoint,room,true,s->{
            try{track(s);}catch(IOException ignored){}
        }));
        status.accept("已加入房间，正在核验发送端身份");
        SSLSocket socket=track((SSLSocket)identity.context().getSocketFactory().createSocket(outer,"anytoss.peer",PORT,true));
        socket.setUseClientMode(false);
        socket.setNeedClientAuth(true);
        boolean modern=handshake(socket,true);
        if(!modern)throw new IOException("对端不支持中继端到端加密");
        socket.setSoTimeout(15_000);
        String fingerprint;
        try{fingerprint=pin((X509Certificate)socket.getSession().getPeerCertificates()[0]);}
        catch(CertificateException|SSLPeerUnverifiedException e){throw new IOException("对端未提供有效身份",e);}
        if(!fingerprint.equals(expected))throw new IOException("对方身份不符，已中止中继传输");
        DataInputStream in=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        DataOutputStream out=new DataOutputStream(socket.getOutputStream());
        int kind=in.readInt();
        String name=Nearby.label(in.readUTF());
        status.sender("中继 · "+endpoint,fingerprint,name);
        if(kind==SHARE&&exchange!=null){
            socket.setSoTimeout(WAIT_MS);
            exchange.run(in,out,fingerprint);
            return null;
        }
        if(kind!=FILES)throw new IOException("中继模式不支持该任务类型");
        int count=in.readInt();
        if(count<1||count>MAX_ITEMS)throw new IOException("批次大小无效");
        Result result=null;
        for(int i=1;i<=count;i++){
            final int index=i;
            result=Transfer.receive(in,out,inbox,offer->{
                status.item(offer.name(),index,count);
                boolean accept=approval.allow(offer);
                socket.setSoTimeout(WAIT_MS);
                return accept;
            },status,fingerprint);
            status.result(result);
            if(result.state()!=State.SAVED)break;
        }
        return result;
    }
}
