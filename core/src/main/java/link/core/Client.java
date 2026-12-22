package link.core;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static link.core.Transfer.*;
import link.core.Transfer.Observer;

/** Shared app controller. Platform hosts own file selection, credentials and document export. */
public final class Client implements Closeable {
    public interface IdentitySource { Lan.Identity load() throws Exception; }
    private final ExecutorService transfers = Executors.newSingleThreadExecutor();
    private final ExecutorService discovery = Executors.newSingleThreadExecutor();
    private final Consumer<String> sink;
    private final IdentitySource keys;
    private final Pairings pairs;
    private String sender;
    private long remaining;
    private boolean textOnly;
    private volatile FolderArchive.Directory shared;
    private volatile Path sharedWritable;
    public void share(FolderArchive.Directory directory){shared=directory;}
    public void shareWritable(Path path){sharedWritable=path;}
    private volatile Lan.Tunnel relayTunnel;
    void relayTunnel(Lan.Tunnel tunnel){relayTunnel=tunnel;}
    private volatile LiveSession activeLive;
    private volatile String livePeerPin;
    private volatile FolderSync folderSync;
    private volatile String lastClipboardHash="";
    private final Path inbox;
    private final String label;
    private final Gson gson = new Gson();
    private volatile Future<?> beacon, listener;
    private volatile Lan current;
    private volatile boolean cancelled;
    private volatile Thread worker;
    private CompletableFuture<Boolean> decision;
    private String awaiting;

    public Client(IdentitySource keys, Path inbox, String label, Consumer<String> sink) {
        this(keys,inbox,label,sink,null);
    }
    public Client(IdentitySource keys, Path inbox, String label, Consumer<String> sink,Path data) {
        this.keys=keys;
        this.pairs=new Pairings(data);
        this.inbox=inbox;
        this.label=Nearby.label(label);
        this.sink=sink;
    }

    public void event(String kind, Object... fields) {
        JsonObject e = new JsonObject();
        e.addProperty("kind",kind);
        for(int i=0;i<fields.length;i+=2) e.add((String)fields[i],gson.toJsonTree(fields[i+1]));
        sink.accept(gson.toJson(e));
    }

    public void init() {
        event("pairs","list",pairs.list());
        try {
            List<String> hosts = Lan.interfaces();
            hosts.add("127.0.0.1");
            event("init","hosts",hosts,"name",label,"limit",MAX_ITEMS);
        } catch (IOException e) { event("error","text","无法读取局域网地址"); }
    }

    private volatile int scanId;
    public synchronized void scan() {
        if (current!=null) {event("scanned");return;}
        stopScan();
        int token=++scanId;
        listener=discovery.submit(()->{
            Set<String> seen=new HashSet<>();
            try {
                Nearby.listen(peer->{
                    if(token!=scanId || seen.size()>=24 || !seen.add(peer.host())) return;
                    JsonObject data=new JsonObject();
                    data.addProperty("host",peer.host());
                    data.addProperty("label",peer.label());
                    data.addProperty("fingerprint",peer.fingerprint());
                    event("found","peer",data);
                });
            } catch(IOException | RuntimeException e) { event("notice","text","无法发现附近设备，请使用手动连接"); }
            finally { if(token==scanId)event("scanned"); }
        });
    }

    public void stopScan() {
        scanId++;
        Future<?> f=listener;
        if(f!=null) f.cancel(true);
    }

    private void stopBeacon() {
        Future<?> f=beacon;
        if(f!=null) f.cancel(true);
    }

    private boolean approve(Offer offer) throws IOException {
        if(!cancelled&&pairs.automatic(sender)&&offer.size()<=remaining
                &&offer.name().toLowerCase(Locale.ROOT).matches(".*[.](jpg|jpeg|png|webp|heic|gif|mp4|mov|mp3|wav|txt|pdf)")){
            remaining-=offer.size();
            event("status","text","已按设备授权自动接收");
            return true;
        }
        String promptId=UUID.randomUUID().toString();
        return prompt(promptId,()->event("offer","id",promptId,"name",offer.name(),"size",offer.size(),
            "hash",offer.sha256(),"sender",sender));
    }

    private boolean prompt(String id,Runnable display) throws IOException {
        CompletableFuture<Boolean> prompt = new CompletableFuture<>();
        synchronized(this) {
            if(cancelled) return false;
            decision=prompt;
            awaiting=id;
        }
        try {
            display.run();
            return prompt.get(90,TimeUnit.SECONDS);
        } catch(TimeoutException e) {
            return false;
        } catch(InterruptedException|ExecutionException e) {
            throw new InterruptedIOException("确认已停止");
        } finally {
            synchronized(this) { decision=null;awaiting=null; }
            event("dismiss");
        }
    }

    public synchronized void answer(String id, boolean accept) {
        if(decision!=null && awaiting.equals(id)) decision.complete(accept);
    }

    private final Observer observer=new Observer(){
        public void sender(String host,String fingerprint,String name){
            sender=fingerprint;
            event("sender","host",host,"fingerprint",fingerprint,"label",name);
        }
        public boolean confirmPair(String host,String fingerprint,String name) throws IOException {
            String id=UUID.randomUUID().toString();
            return prompt(id,()->event("pairOffer","id",id,"host",host,"fingerprint",fingerprint,"label",name));
        }
        public void paired(String host,String fingerprint,String name) throws IOException {
            pairs.add(host,fingerprint,name);
            event("pairs","list",pairs.list());
            event("paired","label",name,"fingerprint",fingerprint,"host",host);
        }
        public void verified(String fingerprint){event("verified","fingerprint",fingerprint);}
        public void accept(String text){
            stopBeacon();
            event("status","text",text);
        }
        public void item(String name,int index,int count){event("item","name",name,"index",index,"count",count);}
        public void progress(long bytes,long total,long speed){event("progress","bytes",bytes,"total",total,"speed",speed);}
        public void result(Result result){
            event("result","state",result.state().name(),"text",result.message(),"size",result.offer().size(),"textOnly",textOnly,
                    "hash",result.offer().sha256(),"file",result.file()==null?null:result.file().getFileName().toString());
            if(result.file()!=null&&result.offer().name().equals("AnyToss-文字.txt")&&result.offer().size()<=65536){
                try(InputStream in=Files.newInputStream(result.file(),LinkOption.NOFOLLOW_LINKS)){
                    byte[] data=new byte[(int)result.offer().size()];
                    new DataInputStream(in).readFully(data);
                    if(hex(digest().digest(data)).equals(result.offer().sha256()))
                        event("receivedText","text",new String(data,java.nio.charset.StandardCharsets.UTF_8));
                }catch(IOException ignored){/* The verified original is still in the inbox. */}
            }
        }
    };

    private interface Job { void run(Lan session) throws Exception; }

    private synchronized void start(Job job) {
        if (current!=null) {event("notice","text","请先完成当前传输");return;}
        stopScan();
        Lan session=new Lan();
        current=session;
        cancelled=false;
        textOnly=false;
        transfers.execute(()->{
            worker=Thread.currentThread();
            try(session){
                if(cancelled) throw new InterruptedIOException();
                job.run(session);
            } catch(Exception e){
                String message=e.getMessage();
                if(e instanceof java.net.SocketTimeoutException) message="等待超时，请重新连接";
                if(e instanceof java.net.ConnectException) message="无法连接，请确认对方已开启接收";
                if(e instanceof javax.net.ssl.SSLHandshakeException) message="安全连接失败，请重新核对接收端指纹";
                event("error","text",cancelled?"已停止，请核对收件箱":message==null?e.getClass().getSimpleName():message);
            } finally {
                stopBeacon();
                synchronized(this) {worker=null;current=null;event("idle");}
            }
        });
    }

    public void send(String host,String fingerprint,List<Item> files) {
        send(host,Lan.PORT,fingerprint,files);
    }
    private void send(String host,int port,String fingerprint,List<Item> files) {
        List<Item> snapshot=new ArrayList<>(files);
        start(session->session.connect(host,port,fingerprint,snapshot,observer,keys.load(),label,false));
    }

    /** Sends a short text or link as a normal verified file. */
    public void sendText(String host,String fingerprint,String text) {
        sendText(host,Lan.PORT,fingerprint,text);
    }
    private void sendText(String host,int port,String fingerprint,String text) {
        start(session->{
            if(text==null||text.trim().isEmpty()||text.length()>16384)throw new IOException("文字需为 1 至 16384 个字符");
            textOnly=true;
            byte[] bytes=text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Item item=new Item("AnyToss-文字.txt",()->new ByteArrayInputStream(bytes));
            session.connect(host,port,fingerprint,Collections.singletonList(item),observer,keys.load(),label,false);
        });
    }

    public void pair(String host,String fingerprint){
        pair(host,Lan.PORT,fingerprint);
    }
    private void pair(String host,int port,String fingerprint){
        start(session->{
            Lan.Identity local=keys.load();
            event("pairCode","code",local.pin());
            session.connect(host,port,fingerprint,Collections.emptyList(),observer,local,label,true);
        });
    }

    public void sendFolder(String host,String fingerprint,String name,FolderArchive.Directory root,Path cache) {
        sendFolder(host,Lan.PORT,fingerprint,name,root,cache);
    }
    public void sendFolder(String host,int port,String fingerprint,String name,FolderArchive.Directory root,Path cache) {
        start(session->{
            Transfer.checkName(name);
            event("status","text","正在打包文件夹 · 请保持前台");
            Path archive=Files.createTempFile(cache,"anytoss-folder-",".zip");
            try {
                FolderArchive.pack(root,archive);
                session.connect(host,port,fingerprint,
                    Collections.singletonList(new Item(name,()->Files.newInputStream(archive))),observer,keys.load(),label,false);
            } finally {
                try { Files.deleteIfExists(archive); }
                catch(IOException e) {event("notice","text","未能清理本机打包缓存");}
            }
        });
    }

    private void runLive(DataInputStream in,DataOutputStream out,String pin,String peerName,boolean server) throws IOException {
        if(server){
            out.writeByte(ACCEPT);
            out.flush();
        }
        LiveSession live=new LiveSession(in,out);
        activeLive=live;
        livePeerPin=pin;
        event("liveConnected","pin",pin,"peer",peerName,"capabilities",liveCaps(pin));
        try{
            live.run(msg->handleLiveIncoming(pin,peerName,msg));
        }finally{
            activeLive=null;
            livePeerPin=null;
            event("liveDisconnected","pin",pin,"peer",peerName);
        }
    }

    private JsonObject liveCaps(String pin){
        JsonObject caps=new JsonObject();
        for(String cap:Pairings.CAPABILITIES)caps.addProperty(cap,pairs.allowed(pin,cap));
        return caps;
    }

    private void handleLiveIncoming(String pin,String peerName,JsonObject msg){
        String type=msg.has("type")?msg.get("type").getAsString():"";
        switch(type){
            case "status" -> event("liveStatus","pin",pin,"peer",peerName,"data",msg);
            case "clipboard" -> {
                if(!pairs.allowed(pin,"clipboard"))return;
                String text=msg.has("text")?msg.get("text").getAsString():"";
                if(text.isEmpty()||text.length()>65536)return;
                String hash=hex(digest().digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                if(hash.equals(lastClipboardHash))return;
                lastClipboardHash=hash;
                event("liveClipboard","pin",pin,"peer",peerName,"text",text,"hash",hash);
            }
            case "notification" -> {
                if(!pairs.allowed(pin,"notifications"))return;
                event("liveNotification","pin",pin,"peer",peerName,"data",msg);
            }
            case "notificationAction" -> {
                if(!pairs.allowed(pin,"notifications"))return;
                event("liveNotificationAction","pin",pin,"peer",peerName,"data",msg);
            }
            case "control" -> {
                if(!pairs.allowed(pin,"remoteControl"))return;
                event("liveControl","pin",pin,"peer",peerName,"data",msg);
            }
            case "syncSignal" -> {
                if(!pairs.allowed(pin,"remoteFiles"))return;
                event("liveSyncSignal","pin",pin,"peer",peerName,"data",msg);
            }
        }
    }

    public void sendLive(JsonObject msg){
        LiveSession live=activeLive;
        if(live==null)return;
        String type=msg.has("type")?msg.get("type").getAsString():"";
        if("clipboard".equals(type)&&msg.has("text")){
            String text=msg.get("text").getAsString();
            String hash=hex(digest().digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            if(hash.equals(lastClipboardHash))return;
            lastClipboardHash=hash;
        }
        try{live.send(msg);}catch(IOException e){event("notice","text","实时协同发送失败");}
    }

    public void enableAutoSync(Path directory,String pin) throws IOException {
        stopAutoSync();
        if(directory==null)return;
        pairs.name(pin);
        folderSync=new FolderSync(directory,(file,hash)->{
            JsonObject sig=new JsonObject();
            sig.addProperty("type","syncSignal");
            sig.addProperty("file",file.getFileName().toString());
            sig.addProperty("sha256",hash);
            sendLive(sig);
            event("autoSyncChanged","file",file.getFileName().toString(),"sha256",hash,"pin",pin);
        });
        event("autoSyncState","enabled",true,"path",directory.toString(),"pin",pin);
    }

    public void stopAutoSync(){
        FolderSync s=folderSync;
        folderSync=null;
        if(s!=null){
            s.close();
            event("autoSyncState","enabled",false);
        }
    }

    private Lan.Exchange shareServer(){
        return (in,out,pin)->{
            String peer=pairs.name(pin);
            FolderArchive.Directory root=shared;
            Path writable=pairs.allowed(pin,"remoteFiles")?sharedWritable:null;
            textOnly=true;
            try{
                SharedFiles.serve(in,out,root,writable,(action,entry)->{
                    if(pairs.allowed(pin,"remoteFiles")&&("browse".equals(action)||"list".equals(action)||"get".equals(action)||"sync".equals(action)))
                        return root==shared&&!cancelled;
                    String id=UUID.randomUUID().toString();
                    return prompt(id,()->event("collabOffer","id",id,"action",action,"entry",entry,"peer",peer,"fingerprint",pin))
                            &&root==shared&&!cancelled;
                },observer);
            }finally{textOnly=false;}
        };
    }

    public void receive(String host, boolean advertise) {
        receive(host,advertise,false);
    }
    public void receive(String host, boolean advertise,boolean continuous) {
        start(session->{
            Lan.Identity identity=keys.load();
            remaining=100L*1024*1024;
            long deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(continuous?10:2);
            Lan next=session;
            do{
            sender=null;
            int wait=(int)Math.max(1,TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime()));
            try(Lan active=next){
            active.exchange(shareServer()).live((in,out,pin)->{
                String peer=pairs.name(pin);
                runLive(in,out,pin,peer,true);
            }).listen(host,Lan.PORT,identity,inbox,inv->{
                String[] qr=null;
                if(!host.equals("127.0.0.1")){
                    try { qr=ConnectionCode.encode(host,identity.fingerprint(),label); }
                    catch(IOException e){event("notice","text","无法生成连接码，请使用手动连接");}
                }
                event("ready","host",host,"code",inv.code(),"qr",qr,"wait",wait,"continuous",continuous);
                if(advertise && !cancelled && !host.equals("127.0.0.1")){
                    beacon=discovery.submit(()->{
                        try { Nearby.announce(host,identity.fingerprint(),label,wait); }
                        catch(IOException|RuntimeException e){event("notice","text","无法广播，请用地址和指纹连接");}
                    });
                }
            },this::approve,observer,label,wait);
            }catch(java.net.SocketTimeoutException timeout){
                if(!continuous||System.nanoTime()<deadline)throw timeout;
            }finally{stopBeacon();}
            if(!continuous||cancelled)return;
            if(System.nanoTime()>=deadline){event("status","text","限时接收已结束");return;}
            synchronized(this){
                if(cancelled)return;
                current=next=new Lan();
            }
            }while(true);
        });
    }

    public synchronized void cancel() {
        stopScan();
        stopBeacon();
        LiveSession live=activeLive;
        if(live!=null)live.close();
        Lan session=current;
        if(session==null||cancelled)return;
        cancelled=true;
        if(decision!=null)decision.complete(false);
        if(worker!=null)worker.interrupt();
        new Thread(session::close,"AnyToss stop").start();
    }

    public static int port(JsonObject m){
        return m.has("port")&&!m.get("port").isJsonNull()&&"127.0.0.1".equals(m.get("host").getAsString())
                ?m.get("port").getAsInt():Lan.PORT;
    }

    private void sendMany(JsonArray targets,List<Item> files){
        List<Item> snapshot=new ArrayList<>(files);
        start(session->{
            if(targets.size()<1||targets.size()>16||snapshot.isEmpty())throw new IOException("请选择文件和 1 至 16 台设备");
            Map<String,String> destinations=new LinkedHashMap<>();
            for(JsonElement entry:targets){
                JsonObject t=entry.getAsJsonObject();
                String id=t.get("pin").getAsString(),host=t.get("host").getAsString();
                pairs.name(id);Lan.address(host);
                if(destinations.put(id,host)!=null)throw new IOException("目标设备重复");
            }
            Lan.Identity local=keys.load();
            ExecutorService pool=Executors.newFixedThreadPool(Math.min(4,destinations.size()));
            List<Future<Boolean>> results=new ArrayList<>();
            try{
                for(String id:destinations.keySet()){
                    String peer=pairs.name(id);
                    results.add(pool.submit(()->{
                        try(Lan active=session.child()){
                            if(cancelled)return false;
                            Result result=active.connect(destinations.get(id),Lan.PORT,id,snapshot,new Observer(){
                                public void accept(String text){event("groupStatus","pin",id,"text",text);}
                                public void item(String name,int index,int count){event("groupStatus","pin",id,"text",index+" / "+count+" · "+name);}
                                public void result(Result r){
                                    event("groupResult","pin",id,"peer",peer,"state",r.state().name(),"file",r.offer().name(),
                                            "text",r.message(),"size",r.offer().size(),"hash",r.offer().sha256());
                                }
                            },local,label,false);
                            return result.state()==State.DELIVERED;
                        }catch(Exception e){
                            event("groupResult","pin",id,"peer",peer,"state","FAILED","text",cancelled?"已停止":"连接或传输失败，请核对设备和收件箱");
                            return false;
                        }
                    }));
                }
                int done=0;
                for(Future<Boolean> result:results)if(result.get())done++;
                event("groupDone","done",done,"count",results.size());
            }finally{
                pool.shutdownNow();
                session.close();
                pool.awaitTermination(5,TimeUnit.SECONDS);
            }
        });
    }
    public void handle(JsonObject m, List<Item> selection) {
        switch(m.get("cmd").getAsString()){
            case "init" -> init();
            case "scan" -> scan();
            case "stopScan" -> stopScan();
            case "receive" -> receive(m.get("host").getAsString(),m.get("advertise").getAsBoolean(),
                    m.has("continuous")&&m.get("continuous").getAsBoolean());
            case "pair" -> pair(m.get("host").getAsString(),port(m),m.get("pin").getAsString());
            case "pairPermission","pairCapability","unpair","clearParts" -> {
                synchronized(this){
                    if(current!=null&&!m.get("cmd").getAsString().equals("pairCapability")){event("notice","text","请先停止当前任务");return;}
                    try{
                        String cmd=m.get("cmd").getAsString();
                        if(cmd.equals("clearParts")){
                            Partials.clear(inbox);event("notice","text","续传缓存已清空");
                        }else if(cmd.equals("pairCapability")){
                            String pin=m.get("pin").getAsString(),cap=m.get("capability").getAsString();
                            boolean enabled=m.get("enabled").getAsBoolean();
                            pairs.setPermission(pin,cap,enabled);
                            event("pairs","list",pairs.list());
                        }else{
                            pairs.change(m.get("pin").getAsString(),cmd.equals("unpair")
                                    ?null:m.get("enabled").getAsBoolean());
                            event("pairs","list",pairs.list());
                        }
                    }catch(IOException e){event("notice","text","操作失败 · "+e.getMessage());}
                }
            }
            case "liveConnect" -> start(session->{
                String host=m.get("host").getAsString(),pin=m.get("pin").getAsString();
                String peer=pairs.name(pin);
                session.connectLive(host,port(m),pin,keys.load(),label,observer,(in,out,remote)->runLive(in,out,remote,peer,false));
            });
            case "liveSend" -> {
                if(m.has("data")&&m.get("data").isJsonObject())sendLive(m.getAsJsonObject("data"));
            }
            case "collab" -> start(session->{
                String host=m.get("host").getAsString(),pin=m.get("pin").getAsString();
                String action=m.get("action").getAsString(),entry=m.has("entry")&&!m.get("entry").isJsonNull()?m.get("entry").getAsString():"";
                pairs.name(pin);
                session.exchange((in,out,peer)->{
                    if(!pin.equals(peer))throw new IOException("对方身份不符");
                    runCollabClient(in,out,peer,action,entry,selection);
                }).connect(host,port(m),pin,Collections.emptyList(),observer,keys.load(),label,false);
            });
            case "sendMany" -> sendMany(m.getAsJsonArray("targets"),selection);
            case "relaySend" -> {
                List<Item> snapshot=new ArrayList<>(selection);
                start(session->{
                    String endpoint=m.get("host").getAsString(),pin=m.get("pin").getAsString(),room=m.get("entry").getAsString();
                    pairs.name(pin);
                    Lan.Tunnel t=resolveTunnel(m);
                    session.tunnel(t).relaySend(endpoint,room,pin,snapshot,observer,keys.load(),label);
                });
            }
            case "relaySendText" -> start(session->{
                String endpoint=m.get("host").getAsString(),pin=m.get("pin").getAsString(),room=m.get("entry").getAsString();
                String text=m.get("text").getAsString();
                if(text==null||text.trim().isEmpty()||text.length()>16384)throw new IOException("文字需为 1 至 16384 个字符");
                pairs.name(pin);
                textOnly=true;
                byte[] bytes=text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                Item item=new Item("AnyToss-文字.txt",()->new ByteArrayInputStream(bytes));
                session.tunnel(resolveTunnel(m)).relaySend(endpoint,room,pin,Collections.singletonList(item),observer,keys.load(),label);
            });
            case "relayCollab" -> start(session->{
                String endpoint=m.get("host").getAsString(),pin=m.get("pin").getAsString(),room=m.get("entry").getAsString();
                String action=m.get("action").getAsString(),path=m.has("path")&&!m.get("path").isJsonNull()?m.get("path").getAsString():"";
                pairs.name(pin);
                session.tunnel(resolveTunnel(m)).exchange((in,out,peer)->{
                    if(!pin.equals(peer))throw new IOException("对方身份不符");
                    runCollabClient(in,out,peer,action,path,selection);
                }).relaySend(endpoint,room,pin,Collections.emptyList(),observer,keys.load(),label);
            });
            case "relayReceive" -> start(session->{
                String endpoint=m.get("host").getAsString(),pin=m.get("pin").getAsString(),room=m.get("entry").getAsString();
                pairs.name(pin);
                remaining=0;
                sender=null;
                session.tunnel(resolveTunnel(m)).exchange(shareServer()).relayReceive(endpoint,room,pin,keys.load(),inbox,this::approve,observer,label);
            });
            case "send" -> send(m.get("host").getAsString(),port(m),m.get("pin").getAsString(),selection);
            case "sendText" -> sendText(m.get("host").getAsString(),port(m),m.get("pin").getAsString(),m.get("text").getAsString());
            case "answer" -> answer(m.get("id").getAsString(),m.get("accept").getAsBoolean());
            case "cancel" -> cancel();
            default -> throw new IllegalArgumentException("未知操作");
        }
    }

    private Lan.Tunnel resolveTunnel(JsonObject m){
        if(relayTunnel!=null)return relayTunnel;
        if(m.has("p2p")&&m.get("p2p").getAsBoolean()){
            String stun=m.has("stun")&&!m.get("stun").isJsonNull()?m.get("stun").getAsString():"";
            int stunPort=m.has("stunPort")&&!m.get("stunPort").isJsonNull()?m.get("stunPort").getAsInt():3478;
            return (ep,room,rx,reg)->Relay.joinWithP2P(ep,room,rx,stun,stunPort,reg);
        }
        return Relay::join;
    }

    private void runCollabClient(DataInputStream in,DataOutputStream out,String peer,String action,String entry,List<Item> selection) throws IOException {
        if("browse".equals(action)){
            List<SharedFiles.Entry> entries=SharedFiles.browse(in,out,entry,observer);
            JsonArray arr=new JsonArray();
            for(SharedFiles.Entry e:entries){
                JsonObject o=new JsonObject();
                o.addProperty("name",e.name());o.addProperty("dir",e.dir());o.addProperty("size",e.size());
                arr.add(o);
            }
            event("sharedBrowse","path",entry,"entries",arr,"pin",peer);
        }else if("mkdir".equals(action)){
            SharedFiles.mkdir(in,out,entry,observer);
            event("notice","text","已在对方共享目录创建 "+entry);
        }else if("put".equals(action)){
            if(selection.isEmpty())throw new IOException("请先选择要上传的文件");
            Item item=selection.get(0);
            String remotePath=entry.isEmpty()?item.name():entry+"/"+item.name();
            SharedFiles.upload(in,out,remotePath,item.source(),observer);
        }else{
            List<String> names=SharedFiles.fetch(in,out,peer,inbox,action,entry,observer);
            if("list".equals(action))event("sharedFiles","names",names,"pin",peer);
        }
    }

    @Override public void close(){
        stopAutoSync();
        LiveSession live=activeLive;
        if(live!=null)live.close();
        cancel();
        transfers.shutdownNow();
        discovery.shutdownNow();
    }
}


