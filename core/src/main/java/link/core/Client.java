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
    private final ExecutorService liveExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AnyToss-Live");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService liveWriter = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AnyToss-LiveOut");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService presenceTimer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "AnyToss-Probe");
        t.setDaemon(true);
        return t;
    });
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
    // Switch the transport and peer together under the client lock. Only the
    // writer thread needs to check the session identity outside that lock.
    private Lan liveLan;
    private String livePeerPin, livePeerName;
    private volatile long lastDeniedAt;
    private final ConcurrentHashMap<String,Long> capOfferCooldown=new ConcurrentHashMap<>();
    private volatile FolderSync folderSync;
    private volatile String lastClipboardHash="";
    private volatile Nearby.Presence udpPresence;
    private volatile ScheduledFuture<?> probeTask;
    private volatile boolean presenceDesired, presenceAdvertise = true;
    private volatile javax.net.ssl.SSLServerSocket passiveServer;
    private volatile Thread passiveThread;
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
            String pin = "";
            try { pin = keys.load().pin(); } catch (Exception ignored) {}
            event("init","hosts",hosts,"name",label,"limit",MAX_ITEMS,"pin",pin);
        } catch (IOException e) { event("error","text","无法读取局域网地址"); }
    }

    private Collection<String> knownHosts() {
        Set<String> hosts = new LinkedHashSet<>();
        for (JsonElement el : pairs.list()) {
            JsonObject o = el.getAsJsonObject();
            if (o.has("host")) hosts.add(o.get("host").getAsString());
        }
        return hosts;
    }

    private void emitFound(Nearby.Peer peer) {
        JsonObject data = new JsonObject();
        data.addProperty("host", peer.host());
        data.addProperty("label", peer.label());
        data.addProperty("fingerprint", peer.fingerprint());
        data.addProperty("online", true);
        event("found", "peer", data);
    }

    public synchronized void enablePresence(boolean enabled, boolean advertise) {
        presenceDesired = enabled;
        presenceAdvertise = advertise;
        if (!enabled) {
            stopPresenceInternal();
            event("presence", "active", false);
            return;
        }
        discovery.submit(() -> {
            try {
                Lan.Identity id = keys.load();
                synchronized (Client.this) {
                    if (!presenceDesired) return;
                    if (udpPresence == null) {
                        try {
                            udpPresence = new Nearby.Presence(id.fingerprint(), label, this::emitFound);
                        } catch (IOException e) {
                            event("notice", "text", "局域网自动发现端口 43822 占用或被防火墙拦截");
                        }
                    }
                    if (udpPresence != null) udpPresence.setAdvertise(presenceAdvertise);
                    if (probeTask == null || probeTask.isCancelled()) {
                        probeTask = presenceTimer.scheduleAtFixedRate(() -> {
                            if (presenceDesired && presenceAdvertise) {
                                Nearby.broadcastOnce(id.fingerprint(), label, true, knownHosts());
                            }
                        }, 0, 5, TimeUnit.SECONDS);
                    }
                    if (current == null) startPassiveServer(id);
                }
                event("presence", "active", true, "pin", id.pin());
            } catch (Exception e) {
                event("notice", "text", "无法初始化本机互联监听：" + e.getMessage());
            }
        });
    }

    private synchronized void stopPresenceInternal() {
        if (probeTask != null) { probeTask.cancel(true); probeTask = null; }
        if (udpPresence != null) { udpPresence.close(); udpPresence = null; }
        stopPassiveServer();
    }

    private synchronized void startPassiveServer(Lan.Identity id) {
        if (passiveServer != null && !passiveServer.isClosed()) return;
        try {
            javax.net.ssl.SSLServerSocket srv = (javax.net.ssl.SSLServerSocket) id.context().getServerSocketFactory()
                    .createServerSocket(Lan.PORT, 8, java.net.InetAddress.getByName("0.0.0.0"));
            srv.setReuseAddress(true);
            passiveServer = srv;
            Thread t = new Thread(() -> passiveLoop(srv, id), "AnyToss-PassiveServer");
            t.setDaemon(true);
            passiveThread = t;
            t.start();
        } catch (IOException ignored) {
            // Port may already be bound by an explicit receive() or another local instance.
        }
    }

    private synchronized void stopPassiveServer() {
        javax.net.ssl.SSLServerSocket srv = passiveServer;
        passiveServer = null;
        if (srv != null) {
            try { srv.close(); } catch (IOException ignored) {}
        }
        if (passiveThread != null) {
            passiveThread.interrupt();
            passiveThread = null;
        }
    }

    private void passiveLoop(javax.net.ssl.SSLServerSocket srv, Lan.Identity id) {
        while (!srv.isClosed() && presenceDesired) {
            javax.net.ssl.SSLSocket socket;
            try {
                socket = (javax.net.ssl.SSLSocket) srv.accept();
            } catch (IOException e) {
                if (srv.isClosed() || !presenceDesired) return;
                continue;
            }
            liveExecutor.submit(() -> handlePassiveSocket(socket, id));
        }
    }

    private void handlePassiveSocket(javax.net.ssl.SSLSocket socket, Lan.Identity id) {
        try (Lan session = new Lan()) {
            session.exchange(shareServer()).live((in, out, pin) -> runLive(session,in,out,pin,true));
            synchronized (this) {
                if (current == null) {
                    remaining = 100L * 1024 * 1024;
                    sender = null;
                }
            }
            session.handleAccepted(socket, inbox, this::approve, observer, label);
        } catch (Exception e) {
            if (presenceDesired && !cancelled) {
                String msg = e.getMessage();
                if (msg != null && !msg.contains("closed") && !msg.contains("reset")) {
                    event("notice", "text", "入站连接未完成：" + msg);
                }
            }
        }
    }

    private volatile int scanId;
    public synchronized void scan() {
        if (current!=null) {event("scanned");return;}
        stopScan();
        int token=++scanId;
        listener=discovery.submit(()->{
            Set<String> seen=new HashSet<>();
            try {
                Lan.Identity id = null;
                try { id = keys.load(); } catch (Exception ignored) {}
                final String selfFp = id == null ? "" : id.fingerprint();
                if (udpPresence != null) {
                    for (int i = 0; i < 3 && token == scanId && !Thread.currentThread().isInterrupted(); i++) {
                        if (id != null) Nearby.broadcastOnce(selfFp, label, true, knownHosts());
                        try { Thread.sleep(1200); } catch (InterruptedException stop) { break; }
                    }
                    return;
                }
                if (id != null) {
                    final String fp = selfFp;
                    presenceTimer.schedule(() -> Nearby.broadcastOnce(fp, label, true, knownHosts()), 150, TimeUnit.MILLISECONDS);
                    presenceTimer.schedule(() -> Nearby.broadcastOnce(fp, label, true, knownHosts()), 1500, TimeUnit.MILLISECONDS);
                }
                Nearby.listen(peer->{
                    if(token!=scanId || peer.fingerprint().equals(selfFp) || seen.size()>=24 || !seen.add(peer.host())) return;
                    emitFound(peer);
                });
            } catch(IOException | RuntimeException e) { event("notice","text","无法发现附近设备，请检查防火墙或使用扫码/手动连接"); }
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

    private synchronized void claimLive(Lan session){
        disconnectLive();
        liveLan=session;
    }

    private synchronized void finishLive(Lan session){
        if(liveLan!=session)return;
        liveLan=null;
        if(activeLive==null)return;
        activeLive.close();
        activeLive=null;
        String pin=livePeerPin, peer=livePeerName;
        livePeerPin=livePeerName=null;
        event("liveDisconnected","pin",pin,"peer",peer);
    }

    private void runLive(Lan session,DataInputStream in,DataOutputStream out,String pin,boolean server) throws IOException {
        String peerName=pairs.name(pin);
        if(server){
            out.writeByte(ACCEPT);
            out.flush();
        }
        try{
            LiveSession live;
            synchronized(this){
                pairs.name(pin); // Pairing may have been removed during connection setup.
                if(server)claimLive(session);
                if(liveLan!=session)return;
                live=new LiveSession(in,out);
                activeLive=live;
                livePeerPin=pin;
                livePeerName=peerName;
                lastClipboardHash="";
                lastDeniedAt=0;
                capOfferCooldown.clear();
                event("liveConnected","pin",pin,"peer",peerName,"capabilities",liveCaps(pin));
                sendLiveCaps(pin);
            }
            live.run(msg->{
                synchronized(Client.this){
                    if(activeLive==live)handleLiveIncoming(pin,peerName,msg);
                }
            });
        }finally{
            finishLive(session);
        }
    }

    private void sendLiveCaps(String pin){
        JsonObject msg=new JsonObject();
        msg.addProperty("type","caps");
        msg.add("capabilities",liveCaps(pin));
        sendLive(msg);
    }

    private JsonObject liveCaps(String pin){
        JsonObject caps=new JsonObject();
        for(String cap:Pairings.CAPABILITIES)caps.addProperty(cap,pairs.allowed(pin,cap));
        return caps;
    }

    private static String capLabel(String cap){
        return switch(cap){
            case "remoteControl" -> "远程遥控本机键鼠/媒体/锁屏";
            case "phoneControl" -> "免调试控机与 Agent 自动化";
            case "clipboard" -> "自动同步剪贴板";
            case "notifications" -> "实时同步手机通知与回复";
            case "remoteFiles" -> "免确认浏览并读写共享目录";
            default -> cap;
        };
    }

    private void offerCapability(String pin,String peerName,String cap,long cooldownMs){
        if(!Pairings.CAPABILITIES.contains(cap))return;
        long now=System.currentTimeMillis();
        Long prev=capOfferCooldown.get(cap);
        if(prev!=null&&now-prev<cooldownMs)return;
        capOfferCooldown.put(cap,now);
        event("liveCapOffer","pin",pin,"peer",peerName,"capability",cap,"label",capLabel(cap));
    }

    private void handleLiveIncoming(String pin,String peerName,JsonObject msg){
        String type=msg.has("type")?msg.get("type").getAsString():"";
        switch(type){
            case "status" -> event("liveStatus","pin",pin,"peer",peerName,"data",msg);
            case "caps" -> {
                if(msg.has("capabilities")&&msg.get("capabilities").isJsonObject())
                    event("livePeerCaps","pin",pin,"peer",peerName,"capabilities",msg.getAsJsonObject("capabilities"));
            }
            case "capRequest" -> {
                String cap=msg.has("capability")?msg.get("capability").getAsString():"";
                if(!Pairings.CAPABILITIES.contains(cap))return;
                if(pairs.allowed(pin,cap)){
                    sendLiveCaps(pin);
                    JsonObject ok=new JsonObject();
                    ok.addProperty("type","capApproved");
                    ok.addProperty("capability",cap);
                    ok.addProperty("label",capLabel(cap));
                    sendLive(ok);
                    return;
                }
                offerCapability(pin,peerName,cap,1200);
            }
            case "capApproved" -> {
                String cap=msg.has("capability")?msg.get("capability").getAsString():"";
                String lbl=msg.has("label")?msg.get("label").getAsString():capLabel(cap);
                event("liveCapApproved","pin",pin,"peer",peerName,"capability",cap,"label",lbl);
            }
            case "openGuide" -> {
                String focus=msg.has("focus")?msg.get("focus").getAsString():"";
                event("liveOpenGuide","pin",pin,"peer",peerName,"focus",focus);
            }
            case "denied" -> {
                String cap=msg.has("capability")?msg.get("capability").getAsString():"";
                String reason=msg.has("message")?msg.get("message").getAsString():"对方未开启该功能授权";
                event("liveDenied","pin",pin,"peer",peerName,"capability",cap,"message",reason);
            }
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
                if(!pairs.allowed(pin,"remoteControl")){
                    long now=System.currentTimeMillis();
                    if(now-lastDeniedAt>3000){
                        lastDeniedAt=now;
                        JsonObject deny=new JsonObject();
                        deny.addProperty("type","denied");
                        deny.addProperty("capability","remoteControl");
                        deny.addProperty("message","已向对方发送遥控权限请求，请在对端点击「允许」");
                        sendLive(deny);
                    }
                    offerCapability(pin,peerName,"remoteControl",10000);
                    return;
                }
                event("liveControl","pin",pin,"peer",peerName,"data",msg);
            }
            case "phoneCmd" -> {
                String reqId=msg.has("id")?msg.get("id").getAsString():"";
                String act=msg.has("action")?msg.get("action").getAsString():"";
                if(!pairs.allowed(pin,"phoneControl")){
                    JsonObject res=new JsonObject();
                    res.addProperty("type","phoneResult");
                    res.addProperty("id",reqId);
                    res.addProperty("action",act);
                    res.addProperty("ok",false);
                    res.addProperty("code","CAP_DENIED");
                    res.addProperty("error","手机尚未允许控机与自动化，已向手机弹出授权请求，请在手机上点「允许」");
                    sendLive(res);
                    offerCapability(pin,peerName,"phoneControl",10000);
                    return;
                }
                event("livePhoneCmd","pin",pin,"peer",peerName,"data",msg);
            }
            case "phoneResult" -> event("livePhoneResult","pin",pin,"peer",peerName,"data",msg);
            case "syncSignal" -> {
                if(!pairs.allowed(pin,"remoteFiles"))return;
                event("liveSyncSignal","pin",pin,"peer",peerName,"data",msg);
            }
        }
    }

    public synchronized void sendLive(JsonObject msg){
        LiveSession live=activeLive;
        if(live==null||msg==null)return;
        JsonObject copy=msg.deepCopy();
        String type=copy.has("type")?copy.get("type").getAsString():"";
        if("clipboard".equals(type)&&copy.has("text")){
            String text=copy.get("text").getAsString();
            String hash=hex(digest().digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            if(hash.equals(lastClipboardHash))return;
            lastClipboardHash=hash;
        }
        liveWriter.execute(()->{
            if(activeLive!=live)return;
            try{live.send(copy);}catch(IOException e){
                if(activeLive==live)event("notice","text","实时协同发送失败");
            }
        });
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
            synchronized(Client.this){
                if(pin.equals(livePeerPin))sendLive(sig);
            }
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
            Path writable=sharedWritable;
            if(root==null)event("notice","text",peer+" 请求查看远程文件，请先在设置中配置共享目录");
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
        stopPassiveServer();
        start(session->{
            try{
            Lan.Identity identity=keys.load();
            remaining=100L*1024*1024;
            long deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(continuous?10:2);
            Lan next=session;
            do{
            sender=null;
            int wait=(int)Math.max(1,TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime()));
            try(Lan active=next){
            active.exchange(shareServer()).live((in,out,pin)->runLive(active,in,out,pin,true))
            .listen(host,Lan.PORT,identity,inbox,inv->{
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
            }finally{
                if(presenceDesired){
                    try{startPassiveServer(keys.load());}catch(Exception ignored){}
                }
            }
        });
    }

    public synchronized void disconnectLive() {
        Lan l = liveLan;
        if(l==null)return;
        finishLive(l);
        new Thread(l::close, "AnyToss live stop").start();
    }

    public synchronized void cancel() {
        stopScan();
        stopBeacon();
        disconnectLive();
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
                            if(activeLive!=null&&pin.equals(livePeerPin))sendLiveCaps(pin);
                        }else{
                            String pin=m.get("pin").getAsString();
                            pairs.change(pin,cmd.equals("unpair")?null:m.get("enabled").getAsBoolean());
                            if(cmd.equals("unpair")&&pin.equals(livePeerPin))disconnectLive();
                            event("pairs","list",pairs.list());
                        }
                    }catch(IOException e){event("notice","text","操作失败 · "+e.getMessage());}
                }
            }
            case "presence" -> enablePresence(
                    m.has("enabled")&&m.get("enabled").getAsBoolean(),
                    !m.has("advertise")||m.get("advertise").getAsBoolean());
            case "disconnectLive" -> disconnectLive();
            case "liveConnect" -> liveExecutor.submit(()->{
                Lan session=new Lan();
                try(session){
                    String host=m.get("host").getAsString(),pin=m.get("pin").getAsString();
                    pairs.name(pin);
                    claimLive(session);
                    session.connectLive(host,port(m),pin,keys.load(),label,observer,(in,out,remote)->runLive(session,in,out,remote,false));
                }catch(Exception e){
                    event("notice","text","实时互联失败 · "+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));
                }finally{
                    finishLive(session);
                }
            });
            case "liveSend" -> {
                if(m.has("data")&&m.get("data").isJsonObject())sendLive(m.getAsJsonObject("data"));
            }
            case "answerCap" -> {
                synchronized(this){
                    try{
                        String pin=m.get("pin").getAsString();
                        String cap=m.get("capability").getAsString();
                        boolean allow=m.get("allow").getAsBoolean();
                        if(!Pairings.CAPABILITIES.contains(cap))throw new IOException("不支持的权限项");
                        String peer=pairs.name(pin);
                        capOfferCooldown.remove(cap);
                        if(allow){
                            pairs.setPermission(pin,cap,true);
                            event("pairs","list",pairs.list());
                            if(activeLive!=null&&pin.equals(livePeerPin)){
                                sendLiveCaps(pin);
                                JsonObject ok=new JsonObject();
                                ok.addProperty("type","capApproved");
                                ok.addProperty("capability",cap);
                                ok.addProperty("label",capLabel(cap));
                                sendLive(ok);
                            }
                            event("notice","text","已允许 "+peer+" 使用「"+capLabel(cap)+"」");
                        }else{
                            if(activeLive!=null&&pin.equals(livePeerPin)){
                                JsonObject deny=new JsonObject();
                                deny.addProperty("type","denied");
                                deny.addProperty("capability",cap);
                                deny.addProperty("message","对方拒绝了「"+capLabel(cap)+"」权限请求");
                                sendLive(deny);
                            }
                            event("notice","text","已拒绝 "+peer+" 的「"+capLabel(cap)+"」请求");
                        }
                    }catch(IOException e){event("notice","text","授权操作失败 · "+e.getMessage());}
                }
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
        presenceDesired=false;
        stopPresenceInternal();
        stopAutoSync();
        disconnectLive();
        cancel();
        transfers.shutdownNow();
        discovery.shutdownNow();
        liveExecutor.shutdownNow();
        liveWriter.shutdownNow();
        presenceTimer.shutdownNow();
    }
}


