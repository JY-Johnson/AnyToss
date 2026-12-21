package link.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Only builds ZIPs for explicit user selections. Received archives are never extracted automatically. */
public final class FolderArchive {
    private FolderArchive() {}
    public interface Directory {
        void list(Visitor visitor) throws IOException;
    }
    public interface Visitor {
        void entry(String name, Directory folder, Transfer.Source source) throws IOException;
    }

    public static Directory local(Path folder) {
        return visitor->{
            if(!Files.isDirectory(folder,LinkOption.NOFOLLOW_LINKS))throw new IOException("不支持目录链接");
            try(DirectoryStream<Path> stream=Files.newDirectoryStream(folder)){
                for(Path path:stream){
                    String name=path.getFileName().toString();
                    if(Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))visitor.entry(name,local(path),null);
                    else if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
                        visitor.entry(name,null,()->Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS));
                    else throw new IOException("目录中有链接或特殊文件，请单独选择普通文件");
                }
            }
        };
    }

    public static void pack(Directory root,Path output) throws IOException{
        try(ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(output)))){
            FolderArchive writer=new FolderArchive();
            writer.add(root,zip,"",0);
        }
        if(Files.size(output)>Transfer.MAX_BYTES)throw new IOException("ZIP 超出单文件上限 2 GiB");
    }

    private final byte[] buffer=new byte[64*1024];
    private long total;
    private int entries;

    private void add(Directory root,ZipOutputStream zip,String prefix,int depth) throws IOException {
        if(depth>40)throw new IOException("文件夹层级超过 40 层");
        root.list((name,folder,source)->{
            if(++entries>10000)throw new IOException("文件夹项目超过 10000 个");
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            if(name==null||name.isEmpty()||name.equals(".")||name.equals("..")
                    ||name.matches("(?s).*[\\p{Cc}\\p{Cf}/\\\\:*?\"<>|].*"))
                throw new IOException("文件夹中有不安全的文件名");
            String path=prefix+name+(folder==null?"":"/");
            zip.putNextEntry(new ZipEntry(path));
            if(folder!=null){
                zip.closeEntry();
                add(folder,zip,path,depth+1);
            }else{
                try(InputStream in=source.open()){
                    if(in==null)throw new IOException("无法打开文件");
                    for(int n;(n=in.read(buffer))!=-1;){
                        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                        total+=n;
                        if(total>Transfer.MAX_BYTES)throw new IOException("文件夹原始大小超过 2 GiB");
                        zip.write(buffer,0,n);
                    }
                }
                zip.closeEntry();
            }
        });
    }
}
