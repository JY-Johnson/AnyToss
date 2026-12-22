package link.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static link.core.Transfer.*;
import link.core.Transfer.Observer;

/** One request per authenticated connection. Never resolve a peer-supplied path directly on disk. */
public final class SharedFiles {
    public interface Consent { boolean allow(String action,String entry) throws IOException; }
    public record Entry(String name,boolean dir,long size) {}

    static List<String> segments(String raw) throws IOException {
        if(raw==null||raw.isEmpty())return Collections.emptyList();
        if(raw.length()>512||raw.startsWith("/")||raw.endsWith("/")||raw.contains("\\"))
            throw new IOException("共享路径无效");
        String[] parts=raw.split("/",-1);
        if(parts.length>20)throw new IOException("目录层级超过上限");
        List<String> out=new ArrayList<>(parts.length);
        for(String part:parts){
            checkName(part);
            if(part.startsWith("."))throw new IOException("不支持隐藏目录或文件");
            out.add(part);
        }
        return out;
    }

    private static FolderArchive.Directory resolveDir(FolderArchive.Directory root,List<String> path) throws IOException {
        FolderArchive.Directory current=root;
        for(String seg:path){
            FolderArchive.Directory[] next=new FolderArchive.Directory[1];
            current.list((name,folder,source)->{
                if(folder!=null&&name.equals(seg))next[0]=folder;
            });
            if(next[0]==null)throw new IOException("共享目录不存在："+seg);
            current=next[0];
        }
        return current;
    }

    private static Path resolveWritable(Path root,List<String> path) throws IOException {
        if(root==null)throw new IOException("对方未开启共享目录写入权限");
        Path realRoot=root.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path current=realRoot;
        for(String seg:path){
            current=current.resolve(seg);
            if(Files.exists(current,LinkOption.NOFOLLOW_LINKS)&&Files.isSymbolicLink(current))
                throw new IOException("不支持符号链接");
        }
        if(!current.normalize().startsWith(realRoot))throw new IOException("目标路径越界");
        return current;
    }

    private static void validate(String action,String entry)throws IOException {
        switch(action){
            case "get","put","mkdir" -> {
                List<String> segs=segments(entry);
                if(segs.isEmpty())throw new IOException("路径不能为空");
            }
            case "browse" -> segments(entry);
            case "list","sync" -> {
                if(!entry.isEmpty())throw new IOException("未知共享操作");
            }
            default -> throw new IOException("未知共享操作");
        }
    }

    static void serve(DataInputStream in,DataOutputStream out,FolderArchive.Directory root,
                      Consent approval,Observer status)throws IOException {
        serve(in,out,root,null,approval,status);
    }

    static void serve(DataInputStream in,DataOutputStream out,FolderArchive.Directory root,Path writableRoot,
                      Consent approval,Observer status)throws IOException {
        String action=in.readUTF(),entry=in.readUTF();
        validate(action,entry);
        if(root==null||!approval.allow(action,entry)){
            out.writeByte(REFUSE);out.flush();status.accept("未授权共享");return;
        }
        if("mkdir".equals(action)){
            Path target=resolveWritable(writableRoot,segments(entry));
            Files.createDirectories(target);
            out.writeByte(ACCEPT);out.writeInt(0);out.flush();
            status.accept("已创建目录 "+entry);
            return;
        }
        if("put".equals(action)){
            List<String> segs=segments(entry);
            Path dir=resolveWritable(writableRoot,segs.subList(0,segs.size()-1));
            Files.createDirectories(dir);
            String expectedName=segs.get(segs.size()-1);
            out.writeByte(ACCEPT);out.flush();
            Result r=Transfer.receive(in,out,dir,o->o.name().equals(expectedName),status,null);
            status.result(r);
            return;
        }
        if("browse".equals(action)){
            FolderArchive.Directory dir=resolveDir(root,segments(entry));
            Map<String,Entry> entries=new TreeMap<>((a,b)->a.compareToIgnoreCase(b));
            dir.list((name,folder,source)->{
                if(name==null||name.startsWith("."))return;
                try{checkName(name);}catch(IOException bad){return;}
                if(entries.size()>=MAX_ITEMS*2)return;
                if(folder!=null){
                    entries.put("0/"+name,new Entry(name,true,0));
                }else if(source!=null){
                    entries.put("1/"+name,new Entry(name,false,-1));
                }
            });
            out.writeByte(ACCEPT);out.writeInt(entries.size());
            for(Entry e:entries.values()){
                out.writeUTF(e.name());
                out.writeBoolean(e.dir());
                out.writeLong(e.size());
            }
            out.flush();
            status.accept("已返回目录列表（"+entries.size()+" 项）");
            return;
        }
        List<String> pathSegs="get".equals(action)?segments(entry):Collections.emptyList();
        FolderArchive.Directory dir=pathSegs.size()>1?resolveDir(root,pathSegs.subList(0,pathSegs.size()-1)):root;
        String wanted=pathSegs.isEmpty()?"":pathSegs.get(pathSegs.size()-1);
        Map<String,Source> items=new TreeMap<>();
        dir.list((name,folder,source)->{
            if(folder!=null||source==null||name.startsWith("."))return;
            if("get".equals(action)&&!name.equals(wanted))return;
            checkName(name);
            if(items.put(name,source)!=null||items.size()>MAX_ITEMS)throw new IOException("请选用不超过 100 个文件且无重名的共享目录");
        });
        out.writeByte(ACCEPT);out.writeInt(items.size());
        int index=0;
        for(Map.Entry<String,Source> item:items.entrySet()){
            String name=item.getKey();
            out.writeUTF(name);
            if("list".equals(action))continue;
            status.item(name,++index,items.size());
            Offer offer=inspect(name,item.getValue());
            out.writeLong(offer.size());out.writeUTF(offer.sha256());out.flush();
            if(!in.readBoolean())continue;
            Result result=Transfer.send(in,out,offer,item.getValue(),status,true);
            status.result(result);
            if(result.state()!=State.DELIVERED)return;
        }
        out.flush();status.accept("共享请求已完成");
    }

    private static boolean present(Path inbox,String name,long size,String hash)throws IOException {
        if(!Files.isDirectory(inbox))return false;
        int dot=name.lastIndexOf('.');
        String stem=dot>0?name.substring(0,dot):name,ext=dot>0?name.substring(dot):"";
        for(int i=0;i<100;i++){
            Path file=inbox.resolve(i==0?name:stem+" ("+i+")"+ext);
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
            if(Files.size(file)==size&&inspect(name,()->Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)).sha256().equals(hash))return true;
        }
        return false;
    }

    static List<Entry> browse(DataInputStream in,DataOutputStream out,String path,Observer status)throws IOException {
        validate("browse",path);
        out.writeUTF("browse");out.writeUTF(path);out.flush();
        if(in.readUnsignedByte()!=ACCEPT)throw new IOException("对方未授权或尚未设置共享文件夹");
        int count=in.readInt();
        if(count<0||count>MAX_ITEMS*2)throw new IOException("共享目录响应无效");
        List<Entry> list=new ArrayList<>(count);
        for(int i=0;i<count;i++){
            String name=in.readUTF();checkName(name);
            boolean dir=in.readBoolean();
            long size=in.readLong();
            list.add(new Entry(name,dir,size));
        }
        status.accept("目录包含 "+count+" 项");
        return list;
    }

    static void mkdir(DataInputStream in,DataOutputStream out,String path,Observer status)throws IOException {
        validate("mkdir",path);
        out.writeUTF("mkdir");out.writeUTF(path);out.flush();
        if(in.readUnsignedByte()!=ACCEPT)throw new IOException("对方未授权创建目录");
        in.readInt();
        status.accept("已创建目录 "+path);
    }

    static Result upload(DataInputStream in,DataOutputStream out,String remotePath,Source source,Observer status)throws IOException {
        validate("put",remotePath);
        List<String> segs=segments(remotePath);
        String name=segs.get(segs.size()-1);
        Offer offer=inspect(name,source);
        out.writeUTF("put");out.writeUTF(remotePath);out.flush();
        if(in.readUnsignedByte()!=ACCEPT)throw new IOException("对方未授权上传到共享目录");
        status.item(name,1,1);
        Result r=Transfer.send(in,out,offer,source,status,false);
        status.result(r);
        return r;
    }

    public static List<String> fetch(DataInputStream in,DataOutputStream out,String pin,Path inbox,String action,
                              String entry,Observer status)throws IOException {
        validate(action,entry);
        out.writeUTF(action);out.writeUTF(entry);out.flush();
        if(in.readUnsignedByte()!=ACCEPT)throw new IOException("对方未授权或尚未设置共享文件夹");
        int count=in.readInt(),skipped=0;
        if(count<0||count>MAX_ITEMS||("get".equals(action)&&count!=1))throw new IOException("共享目录已变更，请重新查看");
        List<String> segs="get".equals(action)?segments(entry):Collections.emptyList();
        String expected=segs.isEmpty()?"":segs.get(segs.size()-1);
        List<String> names=new ArrayList<>();
        long total=0;
        for(int i=1;i<=count;i++){
            String name=in.readUTF();checkName(name);
            if(names.contains(name)||("get".equals(action)&&!expected.equals(name)))throw new IOException("共享文件名不符");
            names.add(name);
            if("list".equals(action))continue;
            status.item(name,i,count);
            long size=in.readLong();String hash=in.readUTF();
            if(size<0||size>MAX_BYTES||!hash.matches("[a-f0-9]{64}"))throw new IOException("共享文件信息无效");
            boolean skip="sync".equals(action)&&present(inbox,name,size,hash);
            if(!skip&&(total+=size)>MAX_BYTES)throw new IOException("本批下载上限为 2 GiB，请分批取件");
            out.writeBoolean(!skip);out.flush();
            if(skip){skipped++;continue;}
            Result r=Transfer.receive(in,out,inbox,o->o.name().equals(name)&&size==o.size()&&hash.equals(o.sha256()),status,pin);
            status.result(r);
            if(r.state()!=State.SAVED)throw new IOException(r.message());
        }
        status.accept("list".equals(action)?"可取件 "+count+" 项":"已保存 "+(count-skipped)+" 项，跳过相同文件 "+skipped+" 项");
        return names;
    }
}
