package link.core;

import com.google.gson.*;
import link.desktop.Main;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.Assert.*;

public class ClientTest {
    @Rule public TemporaryFolder folder=new TemporaryFolder();
    static Lan.Identity identity;
    @BeforeClass public static void cert() throws Exception {identity=Main.identity();}

    static class Events {
        final BlockingQueue<JsonObject> queue=new LinkedBlockingQueue<>();
        void add(String data){queue.add(JsonParser.parseString(data).getAsJsonObject());}
        JsonObject await(String kind) throws Exception{
            for(;;){
                JsonObject next=queue.poll(8,TimeUnit.SECONDS);
                assertNotNull("Missing "+kind,next);
                String name=next.get("kind").getAsString();
                if(name.equals(kind))return next;
                assertNotEquals(next.toString(),"error",name);
            }
        }
    }

    @Test public void batchConfirmationsAreBoundToTheOfferedItem() throws Exception{
        Path inbox=folder.getRoot().toPath().resolve("inbox");
        Events left=new Events(),right=new Events();
        try(Client sender=new Client(()->identity,inbox,"desktop",left::add);
            Client receiver=new Client(()->identity,inbox,"mobile",right::add)){
            receiver.receive("127.0.0.1",false);
            String code=right.await("ready").get("code").getAsString();
            AtomicInteger reads=new AtomicInteger();
            List<Transfer.Item> batch=List.of(
                new Transfer.Item("A.txt",()->new ByteArrayInputStream(new byte[]{11})),
                new Transfer.Item("B.txt",()->new ByteArrayInputStream(new byte[]{22})),
                new Transfer.Item("C.txt",()->{reads.incrementAndGet();return new ByteArrayInputStream(new byte[1]);})
            );
            sender.send("127.0.0.1",code,batch);
            assertEquals(identity.fingerprint(),left.await("verified").get("fingerprint").getAsString());
            JsonObject first=right.await("offer");
            assertFalse(Files.exists(inbox));
            receiver.answer(first.get("id").getAsString(),true);
            assertEquals(1,left.await("progress").get("bytes").getAsInt());
            assertEquals("DELIVERED",left.await("result").get("state").getAsString());
            JsonObject second=right.await("offer");
            receiver.answer(first.get("id").getAsString(),true);
            receiver.answer(second.get("id").getAsString(),false);
            assertEquals("REFUSED",left.await("result").get("state").getAsString());
            right.await("idle");left.await("idle");
            assertEquals(0,reads.get());
            assertArrayEquals(new byte[]{11},Files.readAllBytes(inbox.resolve("A.txt")));
            try(var files=Files.list(inbox)){assertEquals(1,files.count());}
        }
    }

    @Test public void twoFilesAndPersistentFingerprint() throws Exception {
        Path inbox=folder.getRoot().toPath().resolve("inbox");
        Events left=new Events(),right=new Events();
        try(Client sender=new Client(()->identity,inbox,"desktop",left::add);
            Client receiver=new Client(()->identity,inbox,"mobile",right::add)){
            receiver.receive("127.0.0.1",false);right.await("ready");
            sender.send("127.0.0.1",identity.fingerprint(),List.of(
                new Transfer.Item("一.txt",()->new ByteArrayInputStream(new byte[0])),
                new Transfer.Item("二.png",()->new ByteArrayInputStream(new byte[]{23,34}))
            ));
            for(int n=1;n<=2;n++){
                JsonObject item=right.await("item");
                assertEquals(n,item.get("index").getAsInt());
                assertEquals(2,item.get("count").getAsInt());
                receiver.answer(right.await("offer").get("id").getAsString(),true);
                assertEquals("DELIVERED",left.await("result").get("state").getAsString());
            }
            right.await("idle");left.await("idle");
            assertEquals(0,Files.size(inbox.resolve("一.txt")));
            assertArrayEquals(new byte[]{23,34},Files.readAllBytes(inbox.resolve("二.png")));
        }
    }

    @Test public void discoveryOnlyAcceptsTypedPrivateNetworkAnnouncements() throws Exception {
        String host="192.168.1.3", msg="AnyToss/2 "+identity.fingerprint()+" Fold 5";
        assertNull(Nearby.parse(host,"example"));
        assertNull(Nearby.parse(host,"AnyToss/2 "+identity.pin()+" short"));
        assertNull(Nearby.parse("127.0.0.1",msg));
        assertThrows(IOException.class,()->Nearby.parse("8.8.8.8",msg));
        Nearby.Peer p=Nearby.parse(host,msg+"\u202E");
        assertEquals(host,p.host());assertEquals("Fold 5",p.label());
        assertEquals(identity.fingerprint(),p.fingerprint());
    }

    @Test public void stopWaitingAndReopen() throws Exception {
        Events events=new Events();
        try(Client c=new Client(()->identity,folder.getRoot().toPath(),"desktop",events::add)) {
            for(int i=0;i<2;i++){
                c.receive("127.0.0.1",false);events.await("ready");
                c.cancel();events.await("error");events.await("idle");
            }
        }
    }
}
