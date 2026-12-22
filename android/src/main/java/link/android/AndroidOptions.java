package link.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.net.Uri;
import android.provider.DocumentsContract;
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

    void show(){
        new AlertDialog.Builder(host).setTitle("存储、通知与自动化")
                .setItems(new String[]{"收件自动导出 · "+display(EXPORT),"只读共享目录 · "+display(SHARE),
                        "无障碍控机与自动化 · "+(RemoteAccessService.isRunning()?"已开启":"未开启"),
                        "选择通知发送","通知应用与权限"},(d,i)->{
                    switch(i){
                        case 0 -> folderDialog(EXPORT);
                        case 1 -> folderDialog(SHARE);
                        case 2 -> accessibilityDialog();
                        case 3 -> NotificationShare.choose(host,client,prefs);
                        case 4 -> NotificationShare.settings(host,client,prefs);
                    }
                }).setNegativeButton("关闭",null).show();
    }

    private void accessibilityDialog(){
        new AlertDialog.Builder(host).setTitle("无障碍控机与 Agent 自动化")
                .setMessage("当前状态："+(RemoteAccessService.isRunning()?"已开启":"未开启")
                        +"\n\n开启后，无需 USB 调试或无线调试，已授权的电脑与 Agent 即可通过加密互联通道读取界面树、截屏、点击滑动与输入中文。\n\n"
                        +"提示：Android 13+ 首次开启侧载应用的无障碍服务，请先点「应用详情」→ 右上角菜单 →「允许受限设置」，再前往无障碍设置打开「AnyToss · 随传」。")
                .setNegativeButton("关闭",null)
                .setNeutralButton("应用详情",(d,i)->{
                    try{host.startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:"+host.getPackageName())));}
                    catch(RuntimeException e){notice("无法打开应用详情");}
                })
                .setPositiveButton("前往无障碍设置",(d,i)->{
                    try{host.startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));}
                    catch(RuntimeException e){notice("无法打开系统无障碍设置");}
                }).show();
    }

    private void folderDialog(int purpose){
        Uri current=directory(purpose);
        boolean share=purpose==SHARE;
        AlertDialog.Builder dialog=new AlertDialog.Builder(host)
                .setTitle(share?"只读共享目录":"收件自动导出")
                .setMessage((share?"对方请求浏览或取件时需经你确认。请单独选择存放共享文件的目录。":
                        "每次接收成功后，另存一份到指定的本地目录。收件箱原件会保留，注意剩余空间。")
                        +(current==null?"":"\n\n当前目录  "+DocumentsContract.getTreeDocumentId(current)))
                .setNegativeButton("取消",null)
                .setPositiveButton("选择目录",(d,i)->{
                    try{
                        Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                                .putExtra(Intent.EXTRA_LOCAL_ONLY,true)
                                .addFlags(READ|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|(share?0:WRITE));
                        if(current!=null)picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI,document(current));
                        host.startActivityForResult(picker,purpose);
                    }catch(RuntimeException e){notice("无法打开系统文件选择器");}
                });
        if(current!=null)dialog.setNeutralButton("关闭并撤销",(d,i)->{
            replace(purpose,null);
            notice(share?"已关闭目录共享":"已关闭自动导出");
        });
        dialog.show();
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
