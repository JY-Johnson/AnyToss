package link.core;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Only the authenticated pairing exchange can add an identity. Permissions are separate local choices. */
final class Pairings {
    static final Set<String> CAPABILITIES = Set.of("automatic","clipboard","notifications","remoteControl","remoteFiles","phoneControl");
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
                for(String cap:CAPABILITIES){
                    if(entry.has(cap))entry.get(cap).getAsBoolean();
                }
            }
            saved=records;
        }catch(Exception bad){unreadable=true;}
    }
    synchronized JsonArray list(){
        JsonArray a=new JsonArray();
        for(String id:saved.keySet()){
            JsonObject copy=saved.get(id).getAsJsonObject().deepCopy();
            for(String cap:CAPABILITIES)if(!copy.has(cap))copy.addProperty(cap,false);
            a.add(copy);
        }
        return a;
    }
    synchronized boolean automatic(String id){
        return allowed(id,"automatic");
    }
    synchronized boolean allowed(String id,String capability){
        if(id==null||!CAPABILITIES.contains(capability)||!saved.has(id))return false;
        JsonObject entry=saved.getAsJsonObject(id);
        return entry.has(capability)&&entry.get(capability).getAsBoolean();
    }
    synchronized String name(String id) throws IOException {
        if(!saved.has(id))throw new IOException("对方尚未配对或已被移除");
        return saved.getAsJsonObject(id).get("label").getAsString();
    }
    synchronized String host(String id) throws IOException {
        if(!saved.has(id))throw new IOException("对方尚未配对或已被移除");
        return saved.getAsJsonObject(id).get("host").getAsString();
    }
    synchronized void add(String host,String id,String name) throws IOException {
        if(!saved.has(id)&&saved.size()>=50)throw new IOException("已配对 50 台设备，请先移除不用的设备");
        JsonObject peer=saved.has(id)?saved.getAsJsonObject(id).deepCopy():new JsonObject();
        peer.addProperty("host",host);peer.addProperty("fingerprint",id);
        peer.addProperty("label",Nearby.label(name));
        for(String cap:CAPABILITIES)if(!peer.has(cap))peer.addProperty(cap,false);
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
    synchronized void setPermission(String id,String capability,boolean enabled) throws IOException {
        if(!CAPABILITIES.contains(capability))throw new IOException("未知权限项");
        if(!saved.has(id))throw new IOException("设备未配对");
        JsonObject next=saved.deepCopy();
        next.getAsJsonObject(id).addProperty(capability,enabled);
        write(next);
    }
    private void write(JsonObject next) throws IOException {
        if(unreadable)throw new IOException("配对数据不可读，自动权限已停用");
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
