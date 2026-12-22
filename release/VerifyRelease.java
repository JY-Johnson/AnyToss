package link.core;

import java.io.*;
import java.nio.file.*;

/** Run against local assets before publication and against GitHub after publication. */
public final class VerifyRelease {
    public static void main(String[] args) throws Exception {
        boolean live=args.length==1&&args[0].equals("--live");
        Path dist=Path.of(args.length==1&&!live?args[0]:"dist");
        byte[] envelope;
        if(live){
            try(InputStream in=Updates.open(Updates.LATEST)){
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                Updates.copy(in,out,32768,n->{});
                envelope=out.toByteArray();
            }
        }else envelope=Files.readAllBytes(dist.resolve("anytoss.json"));
        for(boolean android:new boolean[]{true,false}){
            Updates.Asset asset=Updates.parse(envelope,Updates.publicKey(),android);
            Path file=dist.resolve(asset.file());
            if(Files.size(file)!=asset.bytes())throw new IOException("Size mismatch");
            try(InputStream in=live?Updates.open(asset.url()):Files.newInputStream(file)){
                String hash=Updates.copy(in,null,asset.bytes(),n->{});
                if(!hash.equals(asset.hash()))throw new IOException("Checksum mismatch");
                System.out.println((live?"GitHub ":"Local ")+asset.file()+" "+hash);
            }
        }
    }
}
