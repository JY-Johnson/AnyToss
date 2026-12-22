package link.desktop;

import com.google.gson.*;
import link.core.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.imageio.*;
import javax.imageio.stream.FileImageInputStream;

/** The Windows host owns this process's private stdin/stdout pipes. No UI server. */
final class WindowBridge {
    static Nearby.Peer readCode(Path source) throws IOException {
        if(!Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS)||Files.size(source)>32L*1024*1024)
            throw new IOException("请选择 32 MiB 以内的图片");
        try(var in=new FileImageInputStream(source.toFile())){
            var readers=ImageIO.getImageReaders(in);
            if(!readers.hasNext())throw new IOException("请选择 PNG 或 JPEG 图片");
            ImageReader reader=readers.next();
            try {
                reader.setInput(in,true,true);
                int longest=Math.max(reader.getWidth(0),reader.getHeight(0));
                if(longest<32||longest>32768)throw new IOException("图片尺寸无效");
                int step=(longest+2047)/2048;
                ImageReadParam options=reader.getDefaultReadParam();
                options.setSourceSubsampling(step,step,0,0);
                var image=reader.read(0,options);
                int w=image.getWidth(),h=image.getHeight();
                return ConnectionCode.decode(w,h,image.getRGB(0,0,w,h,null,0,w));
            }finally{reader.dispose();}
        }
    }

    static int run() throws Exception {
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        JsonObject config=JsonParser.parseString(input.readLine()).getAsJsonObject();
        Path data=Path.of(config.get("data").getAsString());
        Path inbox=Path.of(config.get("inbox").getAsString());
        String pass=config.get("password").getAsString();
        String label=config.get("name").getAsString();
        Files.createDirectories(data);
        try(Client client=new Client(()->Main.loadIdentity(data.resolve("identity.p12"),pass),inbox,label,System.out::println,data);
            Updates updates=Updates.create(data,false,client,(path,asset)->client.event("installWindows",
                    "version",asset.version(),"sha256",asset.hash()))) {
            for(String line;(line=input.readLine())!=null;){
                try {
                    JsonObject request=JsonParser.parseString(line).getAsJsonObject();
                    if("shareDirectory".equals(request.get("cmd").getAsString())){
                        String dir=request.get("path").getAsString();
                        Path p=dir.isEmpty()?null:Path.of(dir);
                        client.share(p==null?null:FolderArchive.local(p));
                        client.shareWritable(p);
                        continue;
                    }
                    if("autoSync".equals(request.get("cmd").getAsString())){
                        String dir=request.has("path")&&!request.get("path").isJsonNull()?request.get("path").getAsString():"";
                        if(dir.isEmpty())client.stopAutoSync();
                        else client.enableAutoSync(Path.of(dir),request.get("pin").getAsString());
                        continue;
                    }
                    if("collab".equals(request.get("cmd").getAsString())){
                        List<Transfer.Item> upload=new ArrayList<>();
                        if(request.has("files")) for(JsonElement item:request.getAsJsonArray("files")){
                            Path path=Path.of(item.getAsString());
                            if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
                                upload.add(new Transfer.Item(path.getFileName().toString(),()->Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)));
                        }
                        client.handle(request,upload);continue;
                    }
                    if(request.get("cmd").getAsString().startsWith("update")){
                        updates.handle(request);
                        continue;
                    }
                    if("codeImage".equals(request.get("cmd").getAsString())){
                        client.event("picking");
                        try{
                            Nearby.Peer p=readCode(Path.of(request.get("path").getAsString()));
                            client.event("codePeer","host",p.host(),"label",p.label(),"fingerprint",p.fingerprint());
                        }catch(IOException|RuntimeException e){
                            client.event("notice","text","未识别到随传连接码，请选择清晰完整的二维码图片");
                        }finally{client.event("picked");}
                        continue;
                    }
                    if(request.has("folder")&&!request.get("folder").isJsonNull()){
                        Path folder=Path.of(request.get("folder").getAsString());
                        client.sendFolder(request.get("host").getAsString(),Client.port(request),request.get("pin").getAsString(),
                                folder.getFileName()+".zip",FolderArchive.local(folder),data);
                        continue;
                    }
                    List<Transfer.Item> files=new ArrayList<>();
                    if(request.has("files")) for(JsonElement item:request.getAsJsonArray("files")){
                        Path path=Path.of(item.getAsString());
                        if(!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                            throw new IOException("文件不可用，请重新选择");
                        files.add(new Transfer.Item(path.getFileName().toString(),
                                ()->Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)));
                    }
                    client.handle(request,files);
                }catch(Exception ex){
                    client.event("error","text","操作失败 · "+ex.getMessage());
                    client.event("idle");
                }
            }
        }
        return 0;
    }
}
