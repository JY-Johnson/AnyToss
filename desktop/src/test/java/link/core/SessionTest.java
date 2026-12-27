package link.core;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.*;
import link.desktop.Main;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import static link.core.Transfer.*;
import link.core.ClientTest.Events;

public class SessionTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static Lan.Identity alice,bob,other;
    private static final String HOST="127.0.0.1";
    private final Events a=new Events(),b=new Events();
    private Path root,inbox;
    private Client left,right;
    @BeforeClass public static void certs() throws Exception {
        alice=Main.identity();bob=Main.identity();other=Main.identity();
    }
    @Before public void setup(){
        root=temp.getRoot().toPath();inbox=root.resolve("inbox");
        left=new Client(()->alice,root.resolve("sent"),"手机",a::add,root.resolve("a"));
        right=receiver();
    }
    private Client receiver(){return new Client(()->bob,inbox,"电脑",b::add,root.resolve("b"));}
    @After public void done(){left.close();right.close();}
    private void listen() throws Exception{
        right.receive(HOST,false);
        assertEquals(bob.pin(),b.await("ready").get("code").getAsString());
    }
    private void allow(String kind,boolean accept) throws Exception{
        right.answer(b.await(kind).get("id").getAsString(),accept);
    }
    private void ended() throws Exception{a.await("idle");b.await("idle");}
    private void pair() throws Exception{
        listen();left.pair(HOST,bob.pin());
        assertEquals(alice.pin(),a.await("pairCode").get("code").getAsString());
        JsonObject offer=b.await("pairOffer");
        assertEquals(alice.fingerprint(),offer.get("fingerprint").getAsString());
        right.answer(offer.get("id").getAsString(),true);
        assertEquals(bob.fingerprint(),a.await("paired").get("fingerprint").getAsString());
        assertEquals(alice.fingerprint(),b.await("paired").get("fingerprint").getAsString());
        ended();
    }
    private void permission(String cmd) throws Exception{
        JsonObject m=new JsonObject();m.addProperty("cmd",cmd);m.addProperty("pin",alice.fingerprint());m.addProperty("enabled",true);
        right.handle(m,List.of());b.await("pairs");
    }
    private void send(String name){left.send(HOST,bob.fingerprint(),List.of(new Item(name,()->new ByteArrayInputStream(new byte[]{3}))));}

    @Test public void bothPinsPersistAutoIsSeparateAndRevocable() throws Exception{
        pair();
        listen();send("first.txt");allow("offer",false);ended();
        assertFalse(Files.exists(inbox));
        permission("pairPermission");
        right.close();right=receiver();
        listen();send("photo.jpg");b.await("result");ended();
        assertTrue(Files.exists(inbox.resolve("photo.jpg")));
        listen();send("app.apk");allow("offer",false);ended();
        permission("unpair");
        listen();send("revoked.txt");allow("offer",false);ended();
        assertFalse(Files.exists(inbox.resolve("revoked.txt")));
    }
    @Test public void declinedPairDoesNotGrantAnything() throws Exception{
        listen();left.pair(HOST,bob.pin());allow("pairOffer",false);a.await("error");ended();
        assertFalse(Files.exists(root.resolve("a/pairs.json")));
        assertFalse(Files.exists(root.resolve("b/pairs.json")));
    }
    @Test public void sameNameDifferentIdentityCannotUseGrant() throws Exception{
        pair();permission("pairPermission");left.close();
        left=new Client(()->other,root,"手机",a::add);
        listen();send("new.txt");
        assertEquals(other.fingerprint(),b.await("sender").get("fingerprint").getAsString());
        allow("offer",false);ended();assertFalse(Files.exists(inbox));
    }
    @Test public void repeatedWindowAcceptsTwoConnectionsAndStops() throws Exception{
        right.receive(HOST,false,true);
        for(int i=0;i<2;i++){
            assertTrue(b.await("ready").get("continuous").getAsBoolean());
            send(i+".txt");allow("offer",true);a.await("idle");b.await("result");
        }
        b.await("ready");right.cancel();b.await("error");b.await("idle");
        assertEquals(2,inbox.toFile().list().length);
    }
    private final byte[] data=new byte[1024*1024+19];
    @Test public void textTransferNeedsApprovalAndPreservesQueue()throws Exception{
        String text="随传 <test>\nhttps://example.org/📚";
        listen();left.sendText(HOST,bob.pin(),text);allow("offer",true);
        assertTrue(a.await("result").get("textOnly").getAsBoolean());
        assertEquals(text,b.await("receivedText").get("text").getAsString());ended();
        assertEquals(text,Files.readString(inbox.resolve("AnyToss-文字.txt")));
        left.sendText(HOST,bob.pin()," ".repeat(10));a.await("error");a.await("idle");
    }
    private void request(String action,String name)throws Exception{
        listen();
        JsonObject m=new JsonObject();
        m.addProperty("cmd","collab");m.addProperty("host",HOST);m.addProperty("pin",bob.fingerprint());
        m.addProperty("action",action);m.addProperty("entry",name);
        left.handle(m,List.of());
    }
    @Test public void shareRequiresFreshConsentAndSyncSkipsIdenticalCopies()throws Exception{
        pair();permission("pairPermission");
        Path shared=Files.createDirectory(root.resolve("share"));
        Path doc=Files.writeString(shared.resolve("hello.txt"),"version 1");
        Files.createDirectory(shared.resolve("private"));
        Files.writeString(shared.resolve(".hidden"),"hidden");
        right.share(FolderArchive.local(shared));
        request("list","");allow("collabOffer",true);
        assertEquals("[\"hello.txt\"]",a.await("sharedFiles").get("names").toString());ended();
        request("get","hello.txt");allow("collabOffer",false);a.await("error");ended();
        assertFalse(Files.exists(root.resolve("sent")));
        request("get","hello.txt");allow("collabOffer",true);a.await("result");ended();
        Files.writeString(doc,"version 2");
        for(int i=0;i<2;i++){request("sync","");allow("collabOffer",true);ended();}
        assertEquals("version 1",Files.readString(root.resolve("sent/hello.txt")));
        assertEquals("version 2",Files.readString(root.resolve("sent/hello (1).txt")));
        assertEquals(2,root.resolve("sent").toFile().list().length);
        request("list","");JsonObject offer=b.await("collabOffer");right.share(null);
        right.answer(offer.get("id").getAsString(),true);a.await("error");ended();
        permission("unpair");request("list","");a.await("error");b.await("error");ended();
    }
    @Test public void parallelDestinationsGiveIndependentReceipts()throws Exception{
        pair();
        String host2="127.0.0.2";
        Events c=new Events();
        try(Client third=new Client(()->other,root.resolve("third"),"平板",c::add,root.resolve("c"))){
            third.receive(host2,false);c.await("ready");left.pair(host2,other.pin());
            third.answer(c.await("pairOffer").get("id").getAsString(),true);a.await("idle");c.await("idle");
            listen();third.receive(host2,false);c.await("ready");
            JsonObject m=new JsonObject();m.addProperty("cmd","sendMany");
            JsonArray targets=new JsonArray();m.add("targets",targets);
            for(Lan.Identity identity:List.of(bob,other)){
                JsonObject t=new JsonObject();t.addProperty("host",identity==bob?HOST:host2);
                t.addProperty("pin",identity.fingerprint());targets.add(t);
            }
            left.handle(m,List.of(new Item("group.txt",()->new ByteArrayInputStream(new byte[]{42}))));
            JsonObject first=b.await("offer"),second=c.await("offer");
            right.answer(first.get("id").getAsString(),true);third.answer(second.get("id").getAsString(),false);
            assertEquals(Set.of("DELIVERED","REFUSED"),Set.of(a.await("groupResult").get("state").getAsString(),a.await("groupResult").get("state").getAsString()));
            assertEquals(1,a.await("groupDone").get("done").getAsInt());ended();c.await("idle");
            assertTrue(Files.exists(inbox.resolve("group.txt")));assertFalse(Files.exists(root.resolve("third/group.txt")));
        }
    }
    private Path interrupt() throws Exception{
        new Random(12).nextBytes(data);
        AtomicInteger opens=new AtomicInteger();
        listen();
        left.send(HOST,bob.pin(),List.of(new Item("film.mp4",()->new ByteArrayInputStream(data,0,
                opens.incrementAndGet()==1?data.length:393216))));
        allow("offer",true);a.await("error");b.await("error");ended();
        assertFalse(Files.exists(inbox.resolve("film.mp4")));
        try(var paths=Files.list(inbox.resolve(".anytoss-parts"))){
            Path part=paths.findFirst().orElseThrow();
            assertEquals(393216,Files.size(part));return part;
        }
    }
    private void retry(boolean resumed) throws Exception{
        listen();left.send(HOST,bob.pin(),List.of(new Item("film.mp4",()->new ByteArrayInputStream(data))));
        allow("offer",true);
        boolean skipped=false;
        for(;;){
            JsonObject e=a.queue.poll(6,TimeUnit.SECONDS);assertNotNull(e);
            if(e.has("text")&&e.get("text").getAsString().contains("已跳过 393216"))skipped=true;
            if(e.get("kind").getAsString().equals("result")){
                assertEquals("DELIVERED",e.get("state").getAsString());break;
            }
            assertNotEquals(e.toString(),"error",e.get("kind").getAsString());
        }
        ended();assertEquals(resumed,skipped);
        assertArrayEquals(data,Files.readAllBytes(inbox.resolve("film.mp4")));
    }
    @Test public void resumeAcrossRestart() throws Exception{
        interrupt();right.close();right=receiver();retry(true);
        assertEquals(1,inbox.toFile().list().length);
    }
    @Test public void corruptPrefixRestartsFromZero() throws Exception{
        Path part=interrupt();Files.write(part,new byte[393216]);retry(false);
    }
    @Test public void differentSenderStartsFromZeroAndCacheIsClearable() throws Exception{
        Path part=interrupt();left.close();left=new Client(()->other,root,"手机",a::add);
        retry(false);assertTrue(Files.exists(part));
        Partials.clear(inbox);assertFalse(Files.exists(part));assertTrue(Files.exists(inbox.resolve("film.mp4")));
    }

    @Test public void relayTransfersEndToEndAndRejectsBadInputsAndWrongPeer() throws Exception{
        pair();
        // Invalid endpoints and rooms are rejected before connecting.
        assertThrows(IOException.class,()->Relay.join("127.0.0.1:4433","a".repeat(32),false,s->{}));
        assertThrows(IOException.class,()->Relay.join("relay.example.org:4433","not-hex",false,s->{}));

        // Spin up a local TLS rendezvous server using a test certificate with SAN=DNS:relay.test.
        Path ksPath=root.resolve("relay.p12");
        String pass="relaypass";
        String exe=File.separatorChar=='\\'?"keytool.exe":"keytool";
        Path keytool=Path.of(System.getProperty("java.home"),"bin",exe);
        Process p=new ProcessBuilder(keytool.toString(),"-genkeypair","-alias","relay","-dname","CN=relay.test",
                "-ext","SAN=dns:relay.test","-keyalg","EC","-groupname","secp256r1","-validity","1",
                "-storetype","PKCS12","-keystore",ksPath.toString(),"-storepass",pass).start();
        assertEquals(0,p.waitFor());
        KeyStore ks=KeyStore.getInstance("PKCS12");
        try(InputStream in=Files.newInputStream(ksPath)){ks.load(in,pass.toCharArray());}
        KeyManagerFactory kmf=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks,pass.toCharArray());
        TrustManagerFactory tmf=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext serverCtx=SSLContext.getInstance("TLS");
        serverCtx.init(kmf.getKeyManagers(),null,null);
        SSLContext clientCtx=SSLContext.getInstance("TLS");
        clientCtx.init(null,tmf.getTrustManagers(),null);

        ExecutorService relayPool=Executors.newCachedThreadPool();
        Map<String,Socket> waiting=new ConcurrentHashMap<>();
        try(SSLServerSocket relay=(SSLServerSocket)serverCtx.getServerSocketFactory()
                .createServerSocket(0,8,InetAddress.getByName("127.0.0.1"))){
            int relayPort=relay.getLocalPort();
            relayPool.submit(()->{
                while(!relay.isClosed()){
                    try{
                        Socket s=relay.accept();
                        relayPool.submit(()->{
                            try{
                                DataInputStream in=new DataInputStream(s.getInputStream());
                                byte[] hdr=new byte[36];in.readFully(hdr);
                                String text=new String(hdr,StandardCharsets.US_ASCII);
                                String room=text.substring(4);
                                Socket peer;
                                synchronized(waiting){
                                    peer=waiting.remove(room);
                                    if(peer==null){waiting.put(room,s);return;}
                                }
                                s.getOutputStream().write('+');s.getOutputStream().flush();
                                peer.getOutputStream().write('+');peer.getOutputStream().flush();
                                relayPool.submit(()->{try{s.getInputStream().transferTo(peer.getOutputStream());peer.shutdownOutput();}catch(IOException ignored){}});
                                relayPool.submit(()->{try{peer.getInputStream().transferTo(s.getOutputStream());s.shutdownOutput();}catch(IOException ignored){}});
                            }catch(IOException ignored){try{s.close();}catch(IOException e){}}
                        });
                    }catch(IOException ignored){break;}
                }
            });
            Lan.Tunnel localTunnel=(ep,room,receiver,reg)->Relay.join(ep,room,receiver,reg,
                    clientCtx.getSocketFactory(),new InetSocketAddress("127.0.0.1",relayPort));
            left.relayTunnel(localTunnel);
            right.relayTunnel(localTunnel);

            // 1. Paired end-to-end TLS-inside-TLS file delivery.
            String room1="0123456789abcdef0123456789abcdef";
            JsonObject rx=new JsonObject();
            rx.addProperty("cmd","relayReceive");rx.addProperty("host","relay.test:"+relayPort);
            rx.addProperty("pin",alice.fingerprint());rx.addProperty("entry",room1);
            right.handle(rx,List.of());
            JsonObject tx=new JsonObject();
            tx.addProperty("cmd","relaySend");tx.addProperty("host","relay.test:"+relayPort);
            tx.addProperty("pin",bob.fingerprint());tx.addProperty("entry",room1);
            byte[] payload="cross-network-e2e-payload".getBytes(StandardCharsets.UTF_8);
            left.handle(tx,List.of(new Item("remote.txt",()->new ByteArrayInputStream(payload))));
            JsonObject ev;
            while((ev=b.queue.poll(5,TimeUnit.SECONDS))!=null){
                if("error".equals(ev.get("kind").getAsString()))fail("receiver error: "+ev+" | sender: "+a.queue);
                if("offer".equals(ev.get("kind").getAsString())){
                    right.answer(ev.get("id").getAsString(),true);break;
                }
            }
            assertNotNull("Missing offer | sender: "+a.queue,ev);
            assertEquals("DELIVERED",a.await("result").get("state").getAsString());
            assertEquals("SAVED",b.await("result").get("state").getAsString());
            ended();
            assertArrayEquals(payload,Files.readAllBytes(inbox.resolve("remote.txt")));

            // 2. Unpaired third party cannot impersonate alice on the relay.
            String room2="fedcba9876543210fedcba9876543210";
            rx.addProperty("entry",room2);
            right.handle(rx,List.of());
            try(Lan rogue=new Lan().tunnel(localTunnel)){
                assertThrows(IOException.class,()->rogue.relaySend("relay.test:"+relayPort,room2,bob.fingerprint(),
                        List.of(new Item("spoof.txt",()->new ByteArrayInputStream(new byte[]{1}))),
                        new Transfer.Observer(){public void accept(String t){}},other,"冒充者"));
            }
            b.await("error");b.await("idle");
            assertFalse(Files.exists(inbox.resolve("spoof.txt")));
        }finally{
            relayPool.shutdownNow();
        }
    }

    @Test public void liveSessionSyncsClipboardNotificationsControlAndPermissions() throws Exception {
        pair();
        // Grant clipboard, notifications, and remoteControl on receiver for alice.
        for(String cap:List.of("clipboard","notifications","remoteControl")){
            JsonObject grant=new JsonObject();
            grant.addProperty("cmd","pairCapability");grant.addProperty("pin",alice.fingerprint());
            grant.addProperty("capability",cap);grant.addProperty("enabled",true);
            right.handle(grant,List.of());b.await("pairs");
        }
        // Enable always-on passive server on right (no manual receive click needed!).
        right.enablePresence(true,false);
        b.await("presence");

        JsonObject conn=new JsonObject();
        conn.addProperty("cmd","liveConnect");conn.addProperty("host",HOST);conn.addProperty("pin",bob.fingerprint());
        left.handle(conn,List.of());
        a.await("liveConnected");b.await("liveConnected");

        // Clipboard sync.
        JsonObject clip=new JsonObject();clip.addProperty("type","clipboard");clip.addProperty("text","实时剪贴板 123");
        left.sendLive(clip);
        assertEquals("实时剪贴板 123",b.await("liveClipboard").get("text").getAsString());

        // Phone notification -> PC.
        JsonObject notif=new JsonObject();
        notif.addProperty("type","notification");notif.addProperty("key","k1");
        notif.addProperty("app","org.chat");notif.addProperty("title","张三");
        notif.addProperty("text","晚上见");notif.addProperty("canReply",true);notif.addProperty("removed",false);
        left.sendLive(notif);
        assertEquals("晚上见",b.await("liveNotification").getAsJsonObject("data").get("text").getAsString());

        // Phone -> PC remote control.
        JsonObject ctrl=new JsonObject();
        ctrl.addProperty("type","control");ctrl.addProperty("action","key");ctrl.addProperty("key","play");
        left.sendLive(ctrl);
        assertEquals("play",b.await("liveControl").getAsJsonObject("data").get("key").getAsString());

        // Concurrent file transfer WHILE Live Sync is still connected (no manual receive needed!).
        send("concurrent.txt");
        allow("offer",true);
        assertEquals("DELIVERED",a.await("result").get("state").getAsString());
        assertEquals("SAVED",b.await("result").get("state").getAsString());
        a.await("idle");
        assertTrue(Files.exists(inbox.resolve("concurrent.txt")));

        // Live Sync still works after concurrent file transfer!
        JsonObject st=new JsonObject();st.addProperty("type","status");st.addProperty("battery",77);st.addProperty("charging",true);
        left.sendLive(st);
        assertEquals(77,b.await("liveStatus").getAsJsonObject("data").get("battery").getAsInt());

        left.disconnectLive();
        a.await("liveDisconnected");b.await("liveDisconnected");
        right.enablePresence(false,false);
        b.await("presence");
    }

    @Test public void liveReconnectKeepsFolderSignalsOnTheirPairedDevice() throws Exception {
        // A second saved peer owns the first watcher. Only Bob is connected.
        left.close();
        new Pairings(root.resolve("a")).add(HOST,other.fingerprint(),"平板");
        left=new Client(()->alice,root.resolve("sent"),"手机",a::add,root.resolve("a"));
        pair();
        for(String cap:List.of("remoteFiles","clipboard")){
            JsonObject grant=new JsonObject();
            grant.addProperty("cmd","pairCapability");grant.addProperty("pin",alice.fingerprint());
            grant.addProperty("capability",cap);grant.addProperty("enabled",true);
            right.handle(grant,List.of());b.await("pairs");
        }
        right.enablePresence(true,false);b.await("presence");
        JsonObject connect=new JsonObject();
        connect.addProperty("cmd","liveConnect");connect.addProperty("host",HOST);
        connect.addProperty("pin",bob.fingerprint());
        left.handle(connect,List.of());a.await("liveConnected");b.await("liveConnected");
        Path watched=Files.createDirectory(root.resolve("watch"));
        left.enableAutoSync(watched,other.fingerprint());
        Files.writeString(watched.resolve("tablet.txt"),"tablet");
        a.await("autoSyncChanged");
        left.enableAutoSync(watched,bob.fingerprint());
        Files.writeString(watched.resolve("desktop.txt"),"desktop");
        a.await("autoSyncChanged");
        // The single writer preserves ordering, so no timeout is needed to assert absence.
        assertEquals("desktop.txt",b.await("liveSyncSignal").getAsJsonObject("data").get("file").getAsString());
        left.stopAutoSync();

        JsonObject clip=new JsonObject();clip.addProperty("type","clipboard");clip.addProperty("text","same text");
        left.sendLive(clip);
        assertEquals("same text",b.await("liveClipboard").get("text").getAsString());
        left.disconnectLive();a.await("liveDisconnected");b.await("liveDisconnected");
        left.handle(connect,List.of());a.await("liveConnected");b.await("liveConnected");
        left.sendLive(clip);
        assertEquals("same text",b.await("liveClipboard").get("text").getAsString());
        JsonObject forget=new JsonObject();forget.addProperty("cmd","unpair");forget.addProperty("pin",bob.fingerprint());
        left.handle(forget,List.of());
        a.await("liveDisconnected");b.await("liveDisconnected");
    }

    @Test public void liveControlDenialAndDynamicCapabilitySync() throws Exception {
        pair();
        right.enablePresence(true,false);
        b.await("presence");

        JsonObject conn=new JsonObject();
        conn.addProperty("cmd","liveConnect");conn.addProperty("host",HOST);conn.addProperty("pin",bob.fingerprint());
        left.handle(conn,List.of());
        a.await("liveConnected");b.await("liveConnected");

        // Initial peer capabilities show remoteControl is false.
        JsonObject peerCaps=a.await("livePeerCaps");
        assertFalse(peerCaps.getAsJsonObject("capabilities").get("remoteControl").getAsBoolean());

        // Sending control before permission is granted triggers explicit denial (not silent drop).
        JsonObject ctrl=new JsonObject();
        ctrl.addProperty("type","control");ctrl.addProperty("action","click");
        left.sendLive(ctrl);
        JsonObject denied=a.await("liveDenied");
        assertEquals("remoteControl",denied.get("capability").getAsString());

        // Dynamically granting remoteControl pushes updated livePeerCaps and allows control immediately.
        JsonObject grant=new JsonObject();
        grant.addProperty("cmd","pairCapability");grant.addProperty("pin",alice.fingerprint());
        grant.addProperty("capability","remoteControl");grant.addProperty("enabled",true);
        right.handle(grant,List.of());b.await("pairs");
        JsonObject updatedCaps=a.await("livePeerCaps");
        assertTrue(updatedCaps.getAsJsonObject("capabilities").get("remoteControl").getAsBoolean());

        left.sendLive(ctrl);
        assertEquals("click",b.await("liveControl").getAsJsonObject("data").get("action").getAsString());

        // Zero-ADB phone automation RPC: denied before phoneControl grant, works immediately once granted.
        JsonObject pCmd=new JsonObject();
        pCmd.addProperty("type","phoneCmd");pCmd.addProperty("id","r1");pCmd.addProperty("action","uiTree");
        left.sendLive(pCmd);
        JsonObject deniedRes=a.await("livePhoneResult").getAsJsonObject("data");
        assertEquals("r1",deniedRes.get("id").getAsString());
        assertFalse(deniedRes.get("ok").getAsBoolean());

        JsonObject pGrant=new JsonObject();
        pGrant.addProperty("cmd","pairCapability");pGrant.addProperty("pin",alice.fingerprint());
        pGrant.addProperty("capability","phoneControl");pGrant.addProperty("enabled",true);
        right.handle(pGrant,List.of());b.await("pairs");
        assertTrue(a.await("livePeerCaps").getAsJsonObject("capabilities").get("phoneControl").getAsBoolean());

        JsonObject pCmd2=new JsonObject();
        pCmd2.addProperty("type","phoneCmd");pCmd2.addProperty("id","r2");pCmd2.addProperty("action","setText");
        pCmd2.addProperty("text","中文自动化测试");
        left.sendLive(pCmd2);
        JsonObject recvCmd=b.await("livePhoneCmd").getAsJsonObject("data");
        assertEquals("中文自动化测试",recvCmd.get("text").getAsString());

        JsonObject okRes=new JsonObject();
        okRes.addProperty("type","phoneResult");okRes.addProperty("id","r2");okRes.addProperty("action","setText");
        okRes.addProperty("ok",true);
        right.sendLive(okRes);
        JsonObject gotRes=a.await("livePhoneResult").getAsJsonObject("data");
        assertTrue(gotRes.get("ok").getAsBoolean());
        assertEquals("r2",gotRes.get("id").getAsString());

        left.disconnectLive();
        a.await("liveDisconnected");b.await("liveDisconnected");
        right.enablePresence(false,false);
        b.await("presence");
    }

    @Test public void multiLevelRemoteBrowseUploadMkdirAndFolderSync() throws Exception {
        pair();
        JsonObject grant=new JsonObject();
        grant.addProperty("cmd","pairCapability");grant.addProperty("pin",alice.fingerprint());
        grant.addProperty("capability","remoteFiles");grant.addProperty("enabled",true);
        right.handle(grant,List.of());b.await("pairs");

        Path shared=Files.createDirectory(root.resolve("rshare"));
        Path sub=Files.createDirectory(shared.resolve("docs"));
        Files.writeString(sub.resolve("manual.txt"),"nested content");
        right.share(FolderArchive.local(shared));
        right.shareWritable(shared);

        // Browse root -> sees docs directory.
        listen();
        JsonObject m=new JsonObject();
        m.addProperty("cmd","collab");m.addProperty("host",HOST);m.addProperty("pin",bob.fingerprint());
        m.addProperty("action","browse");m.addProperty("entry","");
        left.handle(m,List.of());
        JsonObject br=a.await("sharedBrowse");
        assertEquals("docs",br.getAsJsonArray("entries").get(0).getAsJsonObject().get("name").getAsString());
        assertTrue(br.getAsJsonArray("entries").get(0).getAsJsonObject().get("dir").getAsBoolean());
        ended();

        // Download nested file docs/manual.txt.
        listen();
        m.addProperty("action","get");m.addProperty("entry","docs/manual.txt");
        left.handle(m,List.of());
        assertEquals("SAVED",a.await("result").get("state").getAsString());
        ended();
        assertEquals("nested content",Files.readString(root.resolve("sent/manual.txt")));

        // Mkdir + upload into shared directory (write actions still require per-action consent).
        listen();
        m.addProperty("action","mkdir");m.addProperty("entry","uploads");
        left.handle(m,List.of());
        allow("collabOffer",true);
        ended();
        assertTrue(Files.isDirectory(shared.resolve("uploads")));

        listen();
        m.addProperty("action","put");m.addProperty("entry","uploads");
        left.handle(m,List.of(new Item("up.txt",()->new ByteArrayInputStream("uploaded!".getBytes(StandardCharsets.UTF_8)))));
        allow("collabOffer",true);
        assertEquals("DELIVERED",a.await("result").get("state").getAsString());
        ended();
        assertEquals("uploaded!",Files.readString(shared.resolve("uploads/up.txt")));

        // FolderSync detects new file and suppresses echo hash.
        CompletableFuture<String> changed=new CompletableFuture<>();
        try(FolderSync sync=new FolderSync(shared,(p,h)->changed.complete(p.getFileName().toString()))){
            byte[] echoBytes="echo-test".getBytes(StandardCharsets.UTF_8);
            String echoHash=Transfer.inspect("echo.txt",()->new ByteArrayInputStream(echoBytes)).sha256();
            sync.markReceived(echoHash);
            Files.write(shared.resolve("echo.txt"),echoBytes);
            Files.writeString(shared.resolve("fresh.txt"),"brand-new");
            assertEquals("fresh.txt",changed.get(5,TimeUnit.SECONDS));
        }
    }

    @Test public void stunBindingRequestAndResponseDecoding() throws Exception {
        byte[] txId=new byte[12];
        new Random(7).nextBytes(txId);
        byte[] req=HolePunch.buildBindingRequest(txId);
        assertEquals(20,req.length);
        // Build RFC 5389 XOR-MAPPED-ADDRESS response for 203.0.113.45:54321.
        int magic=HolePunch.MAGIC_COOKIE;
        int xPort=54321^(magic>>>16);
        int rawIp=(203<<24)|(0<<16)|(113<<8)|45;
        int xIp=rawIp^magic;
        java.nio.ByteBuffer resp=java.nio.ByteBuffer.allocate(32);
        resp.putShort((short)0x0101);resp.putShort((short)12);resp.putInt(magic);resp.put(txId);
        resp.putShort((short)0x0020);resp.putShort((short)8);resp.put((byte)0);resp.put((byte)1);
        resp.putShort((short)xPort);resp.putInt(xIp);
        HolePunch.PublicEndpoint ep=HolePunch.parseBindingResponse(resp.array(),32,txId);
        assertEquals("203.0.113.45",ep.ip());
        assertEquals(54321,ep.port());
    }

    @Test public void liveOnDemandCapabilityPromptAndApproval() throws Exception {
        pair();
        right.enablePresence(true,false);
        b.await("presence");

        JsonObject connect=new JsonObject();
        connect.addProperty("cmd","liveConnect");
        connect.addProperty("host",HOST);
        connect.addProperty("pin",bob.fingerprint());
        left.handle(connect,List.of());
        a.await("liveConnected");
        b.await("liveConnected");
        JsonObject initialCaps=a.await("livePeerCaps");
        assertFalse(initialCaps.getAsJsonObject("capabilities").get("phoneControl").getAsBoolean());

        // 1. Explicit capRequest triggers liveCapOffer on target.
        JsonObject req=new JsonObject();
        req.addProperty("cmd","liveSend");
        JsonObject reqData=new JsonObject();
        reqData.addProperty("type","capRequest");
        reqData.addProperty("capability","phoneControl");
        req.add("data",reqData);
        left.handle(req,List.of());
        JsonObject offer=b.await("liveCapOffer");
        assertEquals("phoneControl",offer.get("capability").getAsString());
        assertEquals(alice.fingerprint(),offer.get("pin").getAsString());

        // 2. Denying sends liveDenied back without enabling capability.
        JsonObject deny=new JsonObject();
        deny.addProperty("cmd","answerCap");
        deny.addProperty("pin",alice.fingerprint());
        deny.addProperty("capability","phoneControl");
        deny.addProperty("allow",false);
        right.handle(deny,List.of());
        JsonObject denied=a.await("liveDenied");
        assertEquals("phoneControl",denied.get("capability").getAsString());

        // 3. Attempting phoneCmd while denied also auto-prompts liveCapOffer on target.
        JsonObject phoneCmd=new JsonObject();
        phoneCmd.addProperty("cmd","liveSend");
        JsonObject cmdData=new JsonObject();
        cmdData.addProperty("type","phoneCmd");
        cmdData.addProperty("id","req-1");
        cmdData.addProperty("action","screenshot");
        phoneCmd.add("data",cmdData);
        left.handle(phoneCmd,List.of());
        JsonObject errRes=a.await("livePhoneResult");
        assertFalse(errRes.getAsJsonObject("data").get("ok").getAsBoolean());
        JsonObject autoOffer=b.await("liveCapOffer");
        assertEquals("phoneControl",autoOffer.get("capability").getAsString());

        // 4. Approving unlocks immediately (pushes livePeerCaps + liveCapApproved) and next phoneCmd succeeds.
        JsonObject approve=new JsonObject();
        approve.addProperty("cmd","answerCap");
        approve.addProperty("pin",alice.fingerprint());
        approve.addProperty("capability","phoneControl");
        approve.addProperty("allow",true);
        right.handle(approve,List.of());
        JsonObject updatedCaps=a.await("livePeerCaps");
        assertTrue(updatedCaps.getAsJsonObject("capabilities").get("phoneControl").getAsBoolean());
        JsonObject approvedEvt=a.await("liveCapApproved");
        assertEquals("phoneControl",approvedEvt.get("capability").getAsString());

        cmdData.addProperty("id","req-2");
        left.handle(phoneCmd,List.of());
        JsonObject delivered=b.await("livePhoneCmd");
        assertEquals("req-2",delivered.getAsJsonObject("data").get("id").getAsString());

        left.disconnectLive();
        a.await("liveDisconnected");
        b.await("liveDisconnected");
        right.enablePresence(false,false);
        b.await("presence");
    }
}
