package link.core;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Only the authenticated pairing exchange can add an identity. Permission is a separate local choice. */
final class Pairings {
    private final Path file;
    private JsonObject saved=new JsonObject();
    private boolean unreadable;

    Pairings(Path data){
        file=data==null?null:data.resolve("pairs.json");
        if(file==null||Files.notExists(file))return;
        try(Reader r=Files.newBufferedReader(file,StandardCharsets.UTF_8)){
            JsonObject records=JsonParser.parseReader(r).getAsJsonObject();
            if(records.size()>50)throw new IOException();
            for(String id:records.keySet()){
                JsonObject entry=records.getAsJsonObject(id);
                if(!id.matches("[0-9a-f]{64}")||!entry.get("fingerprint").getAsString().equals(id))
                    throw new IOException();
                Lan.address(entry.get("host").getAsString());
                entry.get("label").getAsString();
                entry.get("automatic").getAsBoolean();
            }
            saved=records;
        }catch(Exception bad){unreadable=true;}
    }
    synchronized JsonArray list(){
        JsonArray a=new JsonArray();
        for(String id:saved.keySet())a.add(saved.get(id).deepCopy());
        return a;
    }
    synchronized boolean automatic(String id){
        return id!=null&&saved.has(id)&&saved.getAsJsonObject(id).get("automatic").getAsBoolean();
    }
    synchronized String name(String id) throws IOException {
        if(!saved.has(id))throw new IOException("对方尚未配对或已被移除");
        return saved.getAsJsonObject(id).get("label").getAsString();
    }
    synchronized void add(String host,String id,String name) throws IOException {
        if(!saved.has(id)&&saved.size()>=50)throw new IOException("已配对 50 台设备，请先移除不用的设备");
        JsonObject peer=new JsonObject();
        peer.addProperty("host",host);peer.addProperty("fingerprint",id);
        peer.addProperty("label",Nearby.label(name));peer.addProperty("automatic",false);
        JsonObject next=saved.deepCopy();
        next.add(id,peer);
        write(next);
    }
    synchronized void change(String id,Boolean automatic) throws IOException {
        if(!saved.has(id))throw new IOException("设备未配对");
        JsonObject next=saved.deepCopy();
        if(automatic==null)next.remove(id);
        else next.getAsJsonObject(id).addProperty("automatic",automatic);
        write(next);
    }
    private void write(JsonObject next) throws IOException {
        if(unreadable)throw new IOException("配对数据不可读，自动接收已停用");
        if(file!=null){
            Files.createDirectories(file.getParent());
            Path tmp=Files.createTempFile(file.getParent(),"pairs-",".tmp");
            try{
                Files.write(tmp,next.toString().getBytes(StandardCharsets.UTF_8));
                Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            }finally{Files.deleteIfExists(tmp);}
        }
        saved=next;
    }
}
