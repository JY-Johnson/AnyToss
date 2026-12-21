package link.core;

import com.google.gson.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.net.URL;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class UpdatesTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private KeyPair pair;
    private final byte[] bytes="official asset".getBytes(UTF_8);
    private final BlockingQueue<String> states=new LinkedBlockingQueue<>();
    private final AtomicInteger installs=new AtomicInteger();
    private final AtomicReference<byte[]> served=new AtomicReference<>(bytes);
    private Client client;
    private Updates updater;
    private Path dir;
    private byte[] envelope;

    @Before public void init() throws Exception{
        dir=temp.getRoot().toPath();
        pair=KeyPairGenerator.getInstance("EC").generateKeyPair();
        String hash=Transfer.hex(Transfer.digest().digest(bytes));
        var info=Map.of("bytes",bytes.length,"sha256",hash);
        var data=Map.of("schema","AnyToss/1","version","0.2.10","build",9,"notes","新版","windows",info,"android",info);
        byte[] payload=new Gson().toJson(data).getBytes(UTF_8);
        Signature sig=Signature.getInstance("SHA256withECDSA");
        sig.initSign(pair.getPrivate());sig.update(payload);
        var enc=Base64.getEncoder();
        envelope=new Gson().toJson(Map.of("payload",enc.encodeToString(payload),"signature",enc.encodeToString(sig.sign()))).getBytes(UTF_8);
        client=new Client(()->null,dir,"test",line->{
            var e=JsonParser.parseString(line).getAsJsonObject();
            if(e.has("phase"))states.add(e.get("phase").getAsString());
        });
        updater=new Updates(dir,false,client,(file,asset)->{
            assertArrayEquals(bytes,Files.readAllBytes(file));installs.incrementAndGet();
        },url->new ByteArrayInputStream(url.equals(Updates.LATEST)?envelope:served.get()),pair.getPublic(),"0.2.2",6);
    }
    @After public void close(){updater.close();client.close();}
    private void request(String cmd,boolean auto,String... expected) throws Exception{
        var m=new JsonObject();m.addProperty("cmd",cmd);m.addProperty("autoDownload",auto);updater.handle(m);
        for(String phase:expected)assertEquals(phase,states.poll(4,TimeUnit.SECONDS));
    }
    @Test public void validatesKeyVersionAndPlatform() throws Exception {
        var asset=Updates.parse(envelope,pair.getPublic(),true);
        assertEquals("AnyToss-0.2.10.apk",asset.file());
        assertTrue(Updates.newer(asset,"0.2.9",8));
        assertFalse(Updates.newer(asset,"0.2.10",8));
        assertFalse(Updates.newer(asset,"0.3.0",7));
        assertFalse(Updates.newer(asset,"0.2.2",9));
        assertThrows(SignatureException.class,()->Updates.parse(envelope,Updates.publicKey(),true));
    }
    @Test public void downloadOnlyAfterConsentAndVerifyAgain() throws Exception{
        request("updateCheck",false,"checking","available");
        assertEquals(0,dir.toFile().list().length);
        request("updateDownload",false,"downloading","ready");
        assertEquals(0,installs.get());
        Path file=dir.resolve("AnyToss-0.2.10-Windows-x64.zip");
        Files.write(file,new byte[bytes.length]);
        request("updateInstall",false,"verifying","failed");
        assertEquals(0,installs.get());
    }
    @Test public void automaticDownloadUsesVerifiedCacheAndWaitsForInstall() throws Exception{
        request("updateCheck",true,"checking","downloading","ready");
        served.set(new byte[0]);
        request("updateCheck",false,"checking","ready");
        assertEquals(0,installs.get());
        request("updateInstall",false,"verifying","ready");
        assertEquals(1,installs.get());
    }
    @Test public void corruptTruncatedAndOversizedLeaveNoFiles() throws Exception{
        for(int n:new int[]{0,bytes.length,bytes.length+1}){
            served.set(new byte[n]);
            request("updateCheck",true,"checking","downloading","failed");
            assertEquals(0,dir.toFile().list().length);
        }
    }
    @Test public void rejectUnknownRedirects() throws Exception{
        Updates.checkUrl(new URL(Updates.LATEST));
        Updates.checkUrl(new URL("https://release-assets.githubusercontent.com/asset"));
        for(String s:List.of("http://github.com/","https://github.com.example.org/","https://user@github.com/","https://github.com:8080/"))
            assertThrows(IOException.class,()->Updates.checkUrl(new URL(s)));
    }
}
