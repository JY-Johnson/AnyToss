package link.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static link.core.Transfer.*;
import link.core.Transfer.Observer;

/** One request per authenticated connection. Never resolve a peer-supplied path on the source. */
final class SharedFiles {
    interface Consent { boolean allow(String action,String entry) throws IOException; }
    private static void validate(String action,String entry)throws IOException {
        if("get".equals(action))checkName(entry);
        else if(!entry.isEmpty()||!("list".equals(action)||"sync".equals(action)))
            throw new IOException("未知共享操作");
    }
    static void serve(DataInputStream in,DataOutputStream out,FolderArchive.Directory root,
                      Consent approval,Observer status)throws IOException {
        String action=in.readUTF(),entry=in.readUTF();
        validate(action,entry);
        if(root==null||!approval.allow(action,entry)){
            out.writeByte(REFUSE);out.flush();status.accept("未授权共享");return;
        }
        Map<String,Source> items=new TreeMap<>();
        root.list((name,folder,source)->{
            if(folder!=null||source==null||name.startsWith("."))return;
            if(action.equals("get")&&!name.equals(entry))return;
            checkName(name);
            if(items.put(name,source)!=null||items.size()>MAX_ITEMS)throw new IOException("请选用不超过 100 个文件且无重名的共享目录");
        });
        out.writeByte(ACCEPT);out.writeInt(items.size());
        int index=0;
        for(Map.Entry<String,Source> item:items.entrySet()){
            String name=item.getKey();
            out.writeUTF(name);
            if(action.equals("list"))continue;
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
    static List<String> fetch(DataInputStream in,DataOutputStream out,String pin,Path inbox,String action,
                              String entry,Observer status)throws IOException {
        validate(action,entry);
        out.writeUTF(action);out.writeUTF(entry);out.flush();
        if(in.readUnsignedByte()!=ACCEPT)throw new IOException("对方未授权或尚未设置共享文件夹");
        int count=in.readInt(),skipped=0;
        if(count<0||count>MAX_ITEMS||("get".equals(action)&&count!=1))throw new IOException("共享目录已变更，请重新查看");
        List<String> names=new ArrayList<>();
        long total=0;
        for(int i=1;i<=count;i++){
            String name=in.readUTF();checkName(name);
            if(names.contains(name)||("get".equals(action)&&!entry.equals(name)))throw new IOException("共享文件名不符");
            names.add(name);
            if(action.equals("list"))continue;
            status.item(name,i,count);
            long size=in.readLong();String hash=in.readUTF();
            if(size<0||size>MAX_BYTES||!hash.matches("[a-f0-9]{64}"))throw new IOException("共享文件信息无效");
            boolean skip=action.equals("sync")&&present(inbox,name,size,hash);
            if(!skip&&(total+=size)>MAX_BYTES)throw new IOException("本批下载上限为 2 GiB，请分批取件");
            out.writeBoolean(!skip);out.flush();
            if(skip){skipped++;continue;}
            Result r=Transfer.receive(in,out,inbox,o->o.name().equals(name)&&size==o.size()&&hash.equals(o.sha256()),status,pin);
            status.result(r);
            if(r.state()!=State.SAVED)throw new IOException(r.message());
        }
        status.accept(action.equals("list")?"可取件 "+count+" 项":"已保存 "+(count-skipped)+" 项，跳过相同文件 "+skipped+" 项");
        return names;
    }
}
