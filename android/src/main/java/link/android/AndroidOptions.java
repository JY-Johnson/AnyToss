package link.android;

import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.Settings;
import com.google.gson.JsonObject;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.function.Function;
import link.core.Client;
import link.core.FolderArchive;

/** The two storage grants are independent. A shared directory only needs read access. */
final class AndroidOptions {
    private static final int EXPORT=11, SHARE=12;
    private static final int READ=Intent.FLAG_GRANT_READ_URI_PERMISSION, WRITE=Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private final Activity host;
    private final Client client;
    private final SharedPreferences prefs;
    private final ContentResolver resolver;
    private final Executor io;
    private final Path inbox;
    private final Function<Uri,FolderArchive.Directory> tree;

    AndroidOptions(Activity host,Client client,Executor io,Path inbox,Function<Uri,FolderArchive.Directory> tree){
        this.host=host;
        this.client=client;
        this.io=io;
        this.inbox=inbox;
        this.tree=tree;
        prefs=host.getSharedPreferences("android-options",Context.MODE_PRIVATE);
        resolver=host.getContentResolver();
        refreshShare();
    }

    private Uri directory(int purpose){
        String uri=prefs.getString("folder-"+purpose,null);
        return uri==null?null:Uri.parse(uri);
    }

    private void refreshShare(){
        Uri root=directory(SHARE);
        if(root!=null){
            client.share(tree.apply(root));
            client.shareWritable(null);
        }else{
            try{Files.createDirectories(inbox);}catch(IOException ignored){}
            client.share(FolderArchive.local(inbox));
            client.shareWritable(inbox);
        }
    }

    private String display(int purpose){
        Uri root=directory(purpose);
        if(root==null)return purpose==SHARE?"默认收件箱":"未开启";
        String path=DocumentsContract.getTreeDocumentId(root);
        return path.substring(path.lastIndexOf('/')+1);
    }

    JsonObject statusJson(){
        JsonObject o=new JsonObject();
        boolean postNotif=Build.VERSION.SDK_INT<33
                ||host.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED;
        boolean installPkg=true;
        if(Build.VERSION.SDK_INT>=26){
            try{installPkg=host.getPackageManager().canRequestPackageInstalls();}
            catch(RuntimeException ignored){installPkg=false;}
        }
        o.addProperty("accessibility",RemoteAccessService.isRunning());
        o.addProperty("notifAccess",NotificationShare.isConnected());
        o.addProperty("postNotif",postNotif);
        o.addProperty("installPackages",installPkg);
        o.addProperty("exportDir",display(EXPORT));
        o.addProperty("exportCustom",directory(EXPORT)!=null);
        o.addProperty("shareDir",display(SHARE));
        o.addProperty("shareCustom",directory(SHARE)!=null);
        o.addProperty("allowedNotifCount",NotificationShare.allowedCount(prefs));
        o.addProperty("sdk",Build.VERSION.SDK_INT);
        return o;
    }

    void publishState(boolean open,String focus){
        client.event("androidState","data",statusJson(),"open",open,"focus",focus==null?"":focus);
    }

    void openAccessibility(){
        try{host.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));}
        catch(RuntimeException e){notice("无法打开系统无障碍设置");}
    }

    void openAppDetails(){
        try{host.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:"+host.getPackageName())));}
        catch(RuntimeException e){notice("无法打开应用详情");}
    }

    void openNotifAccess(){
        try{host.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));}
        catch(RuntimeException e){notice("请在系统设置中管理「通知使用权」");}
    }

    void openInstallPerm(){
        try{host.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:"+host.getPackageName())));}
        catch(RuntimeException e){notice("请在系统设置中检查安装未知应用权限");}
    }

    void pickFolder(boolean share){
        int purpose=share?SHARE:EXPORT;
        Uri current=directory(purpose);
        try{
            Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .putExtra(Intent.EXTRA_LOCAL_ONLY,true)
                    .addFlags(READ|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|(share?0:WRITE));
            if(current!=null)picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI,document(current));
            host.startActivityForResult(picker,purpose);
        }catch(RuntimeException e){notice("无法打开系统文件选择器");}
    }

    void clearFolder(boolean share){
        int purpose=share?SHARE:EXPORT;
        replace(purpose,null);
        notice(share?"已恢复默认共享随传收件箱":"已关闭收件自动导出");
        publishState(false,"");
    }

    void listNotifApps(){
        NotificationShare.publishApps(host,client,prefs);
    }

    void saveNotifApps(Set<String> pkgs){
        NotificationShare.saveApps(client,prefs,pkgs);
        publishState(false,"");
    }

    void listNotifMessages(){
        NotificationShare.publishMessages(host,client,prefs);
    }

    boolean selected(int request,Intent result){
        if(request!=SHARE&&request!=EXPORT)return false;
        Uri next=result.getData();
        int flags=request==SHARE?READ:READ|WRITE;
        try{
            if(next==null||!"content".equals(next.getScheme())||!DocumentsContract.isTreeUri(next)
                    ||(result.getFlags()&flags)!=flags)throw new SecurityException();
            document(next);
            if(next.equals(directory(request==SHARE?EXPORT:SHARE))){
                notice("请为共享和自动导出选择不同目录");return true;
            }
            resolver.takePersistableUriPermission(next,flags);
            replace(request,next);
            notice((request==SHARE?"已设置只读共享目录 · ":"已开启收件自动导出 · ")+display(request));
            publishState(false,"");
        }catch(RuntimeException e){notice("无法保留这项授权，请重新选择本地目录");}
        return true;
    }

    private void replace(int purpose,Uri next){
        Uri old=directory(purpose);
        prefs.edit().putString("folder-"+purpose,next==null?null:next.toString()).apply();
        if(purpose==SHARE)refreshShare();
        if(old!=null&&!old.equals(next)){
            try{resolver.releasePersistableUriPermission(old,purpose==SHARE?READ:READ|WRITE);}
            catch(SecurityException ignored){/* Provider or user already revoked it. */}
        }
    }

    private static Uri document(Uri root){
        return DocumentsContract.buildDocumentUriUsingTree(root,DocumentsContract.getTreeDocumentId(root));
    }

    private void notice(String text){client.event("notice","text",text);}

    /** Only runs for an already verified, committed inbox file. Never opens a pre-existing target. */
    void export(String name){
        Uri root=directory(EXPORT);
        if(root==null||name.isEmpty()||name.startsWith("/")||name.contains("/")||name.startsWith("."))return;
        io.execute(()->{
            Uri partial=null;
            try{
                Path source=inbox.resolve(name);
                if(!Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS)||!root.equals(directory(EXPORT)))return;
                partial=DocumentsContract.createDocument(resolver,document(root),"application/octet-stream",
                        "AnyToss-"+UUID.randomUUID()+".part");
                if(partial==null)throw new IOException();
                try(InputStream in=Files.newInputStream(source);OutputStream out=resolver.openOutputStream(partial,"w")){
                    if(out==null)throw new IOException();
                    byte[] buffer=new byte[128*1024];
                    for(int n;(n=in.read(buffer))!=-1;){
                        if(Thread.currentThread().isInterrupted()||!root.equals(directory(EXPORT)))throw new InterruptedIOException();
                        out.write(buffer,0,n);
                    }
                }
                if(!root.equals(directory(EXPORT))||DocumentsContract.renameDocument(resolver,partial,name)==null)
                    throw new IOException();
                partial=null;
                notice("已自动导出 "+name);
            }catch(IOException|RuntimeException e){
                notice("自动导出失败，收件箱原件已保留。请检查目录权限和空间");
            }finally{
                if(partial!=null)try{DocumentsContract.deleteDocument(resolver,partial);}
                catch(IOException|RuntimeException ignored){/* Access may have been revoked mid-copy. */}
            }
        });
    }
}
