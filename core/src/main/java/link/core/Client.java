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
        this.keys=keys;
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
        CompletableFuture<Boolean> prompt = new CompletableFuture<>();
        synchronized(this) {
            if(cancelled) return false;
            decision=prompt;
            awaiting=offer.id();
        }
        try {
            event("offer","id",offer.id(),"name",offer.name(),"size",offer.size(),"hash",offer.sha256());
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
        public void verified(String fingerprint){event("verified","fingerprint",fingerprint);}
        public void accept(String text){
            stopBeacon();
            event("status","text",text);
        }
        public void item(String name,int index,int count){event("item","name",name,"index",index,"count",count);}
        public void progress(long bytes,long total,long speed){event("progress","bytes",bytes,"total",total,"speed",speed);}
        public void result(Result result){
            event("result","state",result.state().name(),"text",result.message(),"size",result.offer().size(),
                    "hash",result.offer().sha256(),"file",result.file()==null?null:result.file().getFileName().toString());
        }
    };

    private interface Job { void run(Lan session) throws Exception; }

    private synchronized void start(Job job) {
        if (current!=null) {event("notice","text","请先完成当前传输");return;}
        stopScan();
        Lan session=new Lan();
        current=session;
        cancelled=false;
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
        List<Item> snapshot=new ArrayList<>(files);
        start(session->session.sendFiles(host,Lan.PORT,fingerprint,snapshot,observer));
    }

    public void sendFolder(String host,String fingerprint,String name,FolderArchive.Directory root,Path cache) {
        start(session->{
            Transfer.checkName(name);
            event("status","text","正在打包文件夹 · 请保持前台");
            Path archive=Files.createTempFile(cache,"anytoss-folder-",".zip");
            try {
                FolderArchive.pack(root,archive);
                session.sendFiles(host,Lan.PORT,fingerprint,
                    Collections.singletonList(new Item(name,()->Files.newInputStream(archive))),observer);
            } finally {
                try { Files.deleteIfExists(archive); }
                catch(IOException e) {event("notice","text","未能清理本机打包缓存");}
            }
        });
    }

    public void receive(String host, boolean advertise) {
        start(session->{
            Lan.Identity identity=keys.load();
            session.receiveFiles(host,Lan.PORT,identity,inbox,inv->{
                String[] qr=null;
                if(!host.equals("127.0.0.1")){
                    try { qr=ConnectionCode.encode(host,identity.fingerprint(),label); }
                    catch(IOException e){event("notice","text","无法生成连接码，请使用手动连接");}
                }
                event("ready","host",host,"code",inv.code(),"qr",qr);
                if(advertise && !cancelled && !host.equals("127.0.0.1")){
                    beacon=discovery.submit(()->{
                        try { Nearby.announce(host,identity.fingerprint(),label); }
                        catch(IOException|RuntimeException e){event("notice","text","无法广播，请用地址和指纹连接");}
                    });
                }
            },this::approve,observer);
        });
    }

    public synchronized void cancel() {
        stopScan();
        stopBeacon();
        Lan session=current;
        if(session==null||cancelled)return;
        cancelled=true;
        if(decision!=null)decision.complete(false);
        if(worker!=null)worker.interrupt();
        new Thread(session::close,"AnyToss stop").start();
    }

    public void handle(JsonObject m, List<Item> selection) {
        switch(m.get("cmd").getAsString()){
            case "init" -> init();
            case "scan" -> scan();
            case "stopScan" -> stopScan();
            case "receive" -> receive(m.get("host").getAsString(),m.get("advertise").getAsBoolean());
            case "send" -> send(m.get("host").getAsString(),m.get("pin").getAsString(),selection);
            case "answer" -> answer(m.get("id").getAsString(),m.get("accept").getAsBoolean());
            case "cancel" -> cancel();
            default -> throw new IllegalArgumentException("未知操作");
        }
    }

    @Override public void close(){
        cancel();
        transfers.shutdownNow();
        discovery.shutdownNow();
    }
}
