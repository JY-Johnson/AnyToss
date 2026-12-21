package link.core;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.file.*;
import java.util.zip.ZipFile;

import static org.junit.Assert.*;

public class FolderArchiveTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();

    @Test public void preservesNestedNamesContentAndEmptyDirectories() throws IOException {
        Path dir=temp.newFolder("share").toPath();
        Path dest=temp.newFile("test.zip").toPath();
        Files.createDirectories(dir.resolve("album/empty"));
        byte[] data={10,20,30};
        Files.write(dir.resolve("album/小图.png"),data);
        FolderArchive.pack(FolderArchive.local(dir),dest);
        try(ZipFile zip=new ZipFile(dest.toFile())){
            assertEquals(3,zip.size());
            assertTrue(zip.getEntry("album/empty/").isDirectory());
            assertArrayEquals(data,zip.getInputStream(zip.getEntry("album/小图.png")).readAllBytes());
        }
    }

    @Test public void rejectUnsafeDocumentProviderNames() throws IOException {
        Path dest=temp.newFile("test.zip").toPath();
        for(String name:new String[]{"..","../private","a\\b","C:stream","/tmp/file"}){
            assertThrows(IOException.class,()->FolderArchive.pack(
                    visitor->visitor.entry(name,null,()->new ByteArrayInputStream(new byte[0])),dest));
        }
    }
}
