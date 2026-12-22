package link.core;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static link.core.Transfer.*;

/** A resume candidate belongs to exactly one TLS identity and one immutable offer. */
final class Partials {
    private static final String DIR=".anytoss-parts";
    private static final long TTL=TimeUnit.HOURS.toMillis(24);

    static Path prepare(Path inbox,String sender,Offer offer) throws IOException {
        String key=sender+"\n"+offer.name()+"\n"+offer.size()+"\n"+offer.sha256();
        Path dir=inbox.resolve(DIR);
        Files.createDirectories(dir);
        Path target=dir.resolve(hex(digest().digest(key.getBytes(StandardCharsets.UTF_8)))+".part");
        prune(dir,target,offer.size(),false);
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("续传临时文件不可用");
        return target;
    }

    static void clear(Path inbox) throws IOException {prune(inbox.resolve(DIR),null,0,true);}

    static void removeEmpty(Path dir){
        try{Files.deleteIfExists(dir);}catch(IOException ignored){/* Other pending transfers. */}
    }

    private static void prune(Path dir,Path target,long required,boolean all) throws IOException {
        if(Files.notExists(dir,LinkOption.NOFOLLOW_LINKS))return;
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IOException("续传目录无效");
        List<Path> others=new ArrayList<>();
        long expires=System.currentTimeMillis()-TTL;
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){
            for(Path p:stream){
                if(!p.getFileName().toString().matches("[a-f0-9]{64}\\.part")||!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))continue;
                if(all||Files.getLastModifiedTime(p).toMillis()<expires||p.equals(target)&&Files.size(p)>=required)
                    Files.deleteIfExists(p);
                else if(!p.equals(target))others.add(p);
            }
        }
        others.sort(Comparator.comparingLong((Path p)->p.toFile().lastModified()).reversed());
        long room=MAX_BYTES-required;
        int kept=0;
        for(Path file:others){
            long bytes=Files.size(file);
            if(kept>=7||bytes>room)Files.deleteIfExists(file);
            else{room-=bytes;kept++;}
        }
    }
}
