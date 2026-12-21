package link.desktop;

import link.core.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.*;

public class ConnectionCodeTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static final String HOST="192.168.31.25", PIN="1a2b".repeat(16);

    @Test public void pngAndRotatedJpegPreserveFullFingerprint() throws Exception {
        String[] rows=ConnectionCode.encode(HOST,PIN,"简一的折叠屏");
        // Same matrix is rendered and read back by the optional WebView2 integration check.
        Files.writeString(Path.of("build","qr-fixture.json"),new com.google.gson.Gson().toJson(rows));
        int side=rows.length*8;
        BufferedImage image=new BufferedImage(side,side,BufferedImage.TYPE_INT_RGB);
        for(int y=0;y<side;y++)for(int x=0;x<side;x++)
            image.setRGB(side-1-y,x,rows[y/8].charAt(x/8)=='1'?0:0xffffff);
        for(String type:new String[]{"png","jpg"}){
            File file=temp.newFile("test."+type);
            assertTrue(ImageIO.write(image,type,file));
            assertEquals(new Nearby.Peer(HOST,PIN,"简一的折叠屏"),WindowBridge.readCode(file.toPath()));
        }
    }

    @Test public void rejectsNonLanMalformedAndShortFingerprints() {
        for(String address:new String[]{"127.0.0.1","8.8.8.8","localhost","10.0.0.999"})
            assertThrows(IOException.class,()->ConnectionCode.encode(address,PIN,"test"));
        assertThrows(IOException.class,()->ConnectionCode.encode(HOST,PIN.substring(0,16),"test"));
        assertThrows(IOException.class,()->ConnectionCode.decode(128,128,new int[128*128]));
    }
}
