package link.android;

import android.annotation.SuppressLint;
import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import android.provider.DocumentsContract;
import android.content.res.Configuration;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import com.google.gson.*;
import link.core.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Only the bundled UI is allowed to call the document and transport bridge. */
public final class MainActivity extends Activity {
    private static final int PICK=1, EXPORT=2, FOLDER=3, PHOTO=4, CODE_IMAGE=5;
    private File capture;
    private static final String ORIGIN="https://anytoss.invalid/";
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final List<Transfer.Item> files=new ArrayList<>();
    private WebView web;
    private Client client;
    private AndroidOptions options;
    private Updates updates;
    private Path inbox, exporting;
    private boolean ready, busy, foreground, ongoing, liveActive, presenceWanted, presenceAdvertise = true;
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private android.net.wifi.WifiManager.MulticastLock multicastLock;
    private volatile android.net.Network wifiNetwork;
    private android.net.ConnectivityManager.NetworkCallback wifiCallback;
    private final List<String> beforeReady=new ArrayList<>();
    private Intent shared;
    private Uri folder;
    private String archiveName;

    @SuppressLint("SetJavaScriptEnabled")
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        if(state!=null&&state.getString("capture")!=null)
            capture=new File(new File(getCacheDir(),"connection-code"),new File(state.getString("capture")).getName());
        inbox=getFilesDir().toPath().resolve("Inbox");
        if(state==null)shared=getIntent();
        registerWifiBinding();
        client=new Client(()->new ReceiverKey().create(),inbox,Build.MODEL,
                json->runOnUiThread(()->emit(json)),getFilesDir().toPath());
        options=new AndroidOptions(this,client,io,inbox,
                root->tree(root,DocumentsContract.getTreeDocumentId(root)));
        updates=Updates.create(getCacheDir().toPath(),true,client,this::installUpdate);
        web=new WebView(this);
        FrameLayout root=new FrameLayout(this);
        root.addView(web);
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            if(Build.VERSION.SDK_INT>=30){
                android.graphics.Insets bars=insets.getInsets(
                        WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            }else{
                v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            }
            // The parent has already reserved the space. Do not apply it again in WebView.
            return Build.VERSION.SDK_INT>=30 ? WindowInsets.CONSUMED : insets.consumeSystemWindowInsets();
        });
        WebSettings settings=web.getSettings();
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setDomStorageEnabled(true);
        settings.setJavaScriptEnabled(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){return true;}
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest req){
                String url=req.getUrl().toString();
                if(url.startsWith(ORIGIN)){
                    String asset=url.substring(ORIGIN.length());
                    String mime=switch(asset){
                        case "index.html" -> "text/html";
                        case "styles.css" -> "text/css";
                        case "app.js","art.js","collab.js","i18n.js","liquid-glass.js" -> "application/javascript";
                        default -> null;
                    };
                    if(mime!=null) try{
                        return new WebResourceResponse(mime,"UTF-8",getAssets().open(asset));
                    }catch(IOException ignored){}
                }
                return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));
            }
        });
        web.addJavascriptInterface(new Bridge(),"AnyTossHost");
        web.loadUrl(ORIGIN+"index.html");
        if(Build.VERSION.SDK_INT>=33){
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,this::handleBack);
        }
    }

    public final class Bridge {
        @JavascriptInterface public void post(String data){
            if(data.length()>128*1024)return;
            runOnUiThread(()->{
                if(isDestroyed()||! (ORIGIN+"index.html").equals(web.getUrl()))return;
                try { command(JsonParser.parseString(data).getAsJsonObject()); }
                catch(Exception e){ client.event("notice","text","操作不可用，请重试"); }
            });
        }
    }

    private void emit(String json){
        if(isDestroyed())return;
        if(!ready){beforeReady.add(json);return;}
        JsonObject event=JsonParser.parseString(json).getAsJsonObject();
        String kind=event.get("kind").getAsString();
        if(kind.equals("result")){
            String state=event.get("state").getAsString();
            if("DELIVERED".equals(state)&&!(event.has("textOnly")&&event.get("textOnly").getAsBoolean())){
                if(folder!=null)folder=null;
                else if(!files.isEmpty())files.remove(0);
            }
            if(("SAVED".equals(state)||"SAVED_ACK_FAILED".equals(state))&&event.has("file")&&!event.get("file").isJsonNull())
                options.export(event.get("file").getAsString());
        }
        if(kind.equals("liveConnected")){
            liveActive=true;
            if(!ongoing)ongoing=TransferService.begin(this,client);
            sendBatteryStatus();
            NotificationShare.setLiveForwarder(msg->client.sendLive(msg),getSharedPreferences("android-options",Context.MODE_PRIVATE));
            attachClipboardWatcher();
        }
        if(kind.equals("liveDisconnected")){
            liveActive=false;
            NotificationShare.setLiveForwarder(null,null);
            detachClipboardWatcher();
            if(ongoing&&!busy){TransferService.end(this,client);ongoing=false;}
        }
        if(kind.equals("livePhoneCmd")&&event.has("data")){
            RemoteAccessService.execute(this,event.getAsJsonObject("data"),res->client.sendLive(res));
        }
        if(kind.equals("liveOpenGuide")){
            String focus=event.has("focus")&&!event.get("focus").isJsonNull()?event.get("focus").getAsString():"";
            options.publishState(true,focus);
            return;
        }
        if(kind.equals("liveClipboard")&&event.has("text")){
            String text=event.get("text").getAsString();
            if(foreground&&hasWindowFocus()&&!text.isEmpty()&&text.length()<=65536){
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("AnyToss",text));
            }
        }
        if(kind.equals("liveNotificationAction")&&event.has("data")){
            JsonObject d=event.getAsJsonObject("data");
            String key=d.has("key")?d.get("key").getAsString():"";
            String action=d.has("action")?d.get("action").getAsString():"";
            String reply=d.has("text")&&!d.get("text").isJsonNull()?d.get("text").getAsString():"";
            NotificationShare.handleRemoteAction(this,key,action,reply);
        }
        if(kind.equals("idle")){
            if(!liveActive){
                TransferService.end(this,client);
                ongoing=false;
            }
            busy=false;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        if(ongoing){
            switch(kind){
                case "offer","pairOffer","collabOffer","liveCapOffer" -> TransferService.update(client,"有新请求，点此返回确认");
                case "ready" -> TransferService.update(client,"正在等待设备连接");
                case "status","item" -> TransferService.update(client,"正在处理传输任务");
            }
        }
        web.evaluateJavascript("window.onHost("+json+")",null);
    }

    private void command(JsonObject m) {
        String cmd=m.get("cmd").getAsString();
        switch(cmd){
            case "enableBackground" -> {
                if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        !=android.content.pm.PackageManager.PERMISSION_GRANTED){
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},91);
                }else client.event("background","enabled",TransferService.available(this));
            }
            case "updateStatus","updateCheck","updateDownload","updateInstall" -> {
                if(cmd.equals("updateInstall")&&(busy||!foreground||!files.isEmpty()||folder!=null)){
                    client.event("notice","text","请先完成传输或移除待发文件");return;
                }
                updates.handle(m);
            }
            case "init" -> {
                ready=true;
                systemTheme(getResources().getConfiguration());
                client.init();
                options.publishState(false,"");
                for(String event:beforeReady)emit(event);
                beforeReady.clear();
                if(shared!=null){acceptShare(shared);shared=null;}
            }
            case "appearance" -> {
                boolean night=m.get("dark").getAsBoolean();
                int flags=night?0:View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                getWindow().getDecorView().setSystemUiVisibility(flags);
                getWindow().getDecorView().setBackgroundColor(night?0xff18191e:0xfffafafa);
            }
            case "pick" -> {
                if(!busy) startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true).putExtra(Intent.EXTRA_LOCAL_ONLY,true),PICK);
            }
            case "photo","codeImage" -> {if(!busy)openCode(cmd.equals("photo"));}
            case "folder" -> {
                if(!busy)startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .putExtra(Intent.EXTRA_LOCAL_ONLY,true), FOLDER);
            }
            case "clear" -> { if(!busy){files.clear();folder=null;publishFiles();} }
            case "inbox" -> {if(!busy)showInbox();}
            case "androidExportFile" -> {
                if(!busy&&m.has("name")){
                    String name=m.get("name").getAsString();
                    if(!name.isEmpty()&&!name.contains("/")&&!name.contains("\\")&&!name.startsWith(".")){
                        Path file=inbox.resolve(name);
                        if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){
                            exporting=file;
                            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                                    .putExtra(Intent.EXTRA_LOCAL_ONLY,true).putExtra(Intent.EXTRA_TITLE,name),EXPORT);
                        }
                    }
                }
            }
            case "androidOptions" -> {if(foreground)options.publishState(true,m.has("focus")?m.get("focus").getAsString():"");}
            case "androidState" -> options.publishState(false,"");
            case "androidOpenAccessibility" -> options.openAccessibility();
            case "androidOpenAppDetails" -> options.openAppDetails();
            case "androidOpenNotifAccess" -> options.openNotifAccess();
            case "androidOpenInstallPerm" -> options.openInstallPerm();
            case "androidRequestPostNotif" -> {
                if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        !=android.content.pm.PackageManager.PERMISSION_GRANTED){
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},92);
                }else{
                    options.publishState(false,"");
                    client.event("notice","text","通知权限已开启");
                }
            }
            case "androidPickDir" -> {if(!busy)options.pickFolder("share".equals(m.has("field")?m.get("field").getAsString():""));}
            case "androidClearDir" -> {if(!busy)options.clearFolder("share".equals(m.has("field")?m.get("field").getAsString():""));}
            case "androidNotifApps" -> options.listNotifApps();
            case "androidSaveNotifApps" -> {
                Set<String> pkgs=new HashSet<>();
                if(m.has("apps")&&m.get("apps").isJsonArray())
                    for(JsonElement el:m.getAsJsonArray("apps"))if(el.isJsonPrimitive())pkgs.add(el.getAsString());
                options.saveNotifApps(pkgs);
            }
            case "androidNotifMessages" -> options.listNotifMessages();
            case "clipboardRead" -> {
                if(!foreground||!hasWindowFocus())return;
                ClipData clip=getSystemService(ClipboardManager.class).getPrimaryClip();
                draft("clipboard",clip==null||clip.getItemCount()==0?null:clip.getItemAt(0).getText());
            }
            case "clipboardWrite" -> {
                if(!foreground||!hasWindowFocus())return;
                String value=m.get("text").getAsString();
                if(value.isEmpty()||value.length()>16384)throw new IllegalArgumentException();
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("AnyToss",value));
                if(Build.VERSION.SDK_INT<33)client.event("notice","text","已复制到剪贴板");
            }
            case "openUrl" -> {
                String url=m.get("url").getAsString();
                if(url.startsWith("https://")||url.startsWith("http://")){
                    try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}
                    catch(RuntimeException e){client.event("notice","text","无法打开链接");}
                }
            }
            case "presence" -> {
                presenceWanted=m.has("enabled")&&m.get("enabled").getAsBoolean();
                presenceAdvertise=!m.has("advertise")||m.get("advertise").getAsBoolean();
                if(presenceWanted&&foreground)acquireMulticast();
                else if(!presenceWanted&&!ongoing)releaseMulticast();
                client.enablePresence(presenceWanted&&foreground,presenceAdvertise);
            }
            case "disconnectLive" -> client.disconnectLive();
            case "liveConnect" -> {
                if(!foreground)return;
                client.handle(m,files);
            }
            case "liveSend" -> client.handle(m,files);
            case "send","sendText","sendMany","receive","pair","collab","relaySend","relaySendText","relayCollab","relayReceive" -> {
                if(busy){client.event("notice","text","请先完成当前任务");return;}
                if(!foreground){client.event("idle");return;}
                if(("sendMany".equals(cmd)||"relaySend".equals(cmd))&&folder!=null){
                    client.event("notice","text","群发和跨网发送请先选择普通文件");client.event("idle");return;
                }
                busy=true;
                try{
                    if(m.has("background")&&m.get("background").getAsBoolean()){
                        ongoing=TransferService.begin(this,client);
                        if(!ongoing)client.event("notice","text","后台任务不可用，请保持前台并检查通知权限");
                    }
                    if(!ongoing)getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if(cmd.equals("send")&&folder!=null){
                        client.sendFolder(m.get("host").getAsString(),Client.port(m),m.get("pin").getAsString(),
                                archiveName,tree(folder,DocumentsContract.getTreeDocumentId(folder)),getCacheDir().toPath());
                    }else client.handle(m,files);
                }catch(RuntimeException e){
                    client.event("idle");throw e;
                }
            }
            case "scan" -> {if(foreground)client.scan();}
            default -> client.handle(m,files);
        }
    }

    @SuppressWarnings("deprecation")
    private void installUpdate(Path apk,Updates.Asset asset) throws IOException {
        android.content.pm.PackageManager pm=getPackageManager();
        var next=pm.getPackageArchiveInfo(apk.toString(),android.content.pm.PackageManager.GET_SIGNATURES);
        try{
            var current=pm.getPackageInfo(getPackageName(),android.content.pm.PackageManager.GET_SIGNATURES);
            if(next==null||!getPackageName().equals(next.packageName)||next.versionCode!=asset.build()
                    ||!asset.version().equals(next.versionName)||next.versionCode<=current.versionCode
                    ||current.signatures==null||current.signatures.length!=1||!Arrays.equals(current.signatures,next.signatures))
                throw new IOException("安装包与当前应用不匹配");
        }catch(android.content.pm.PackageManager.NameNotFoundException e){throw new IOException(e);}
        runOnUiThread(()->{
            if(isDestroyed()||!foreground||busy||!files.isEmpty()||folder!=null)return;
            try{
                if(!pm.canRequestPackageInstalls()){
                    client.event("androidInstallPerm");
                    return;
                }
                Uri uri=androidx.core.content.FileProvider.getUriForFile(this,getPackageName()+".capture",apk.toFile());
                startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            }catch(RuntimeException e){client.event("notice","text","无法打开系统安装器，请检查系统设置");}
        });
    }

    private void publishFiles(){
        List<String> names=new ArrayList<>();
        for(Transfer.Item file:files)names.add(file.name());
        client.event("chosen","names",names);
    }

    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);
        if(capture!=null)state.putString("capture",capture.getName());
    }

    private void openCode(boolean camera){
        try{
            if(camera){
                capture=CodePhoto.create(this);
                Uri output=CodePhoto.uri(this,capture);
                Intent intent=new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                        .putExtra(android.provider.MediaStore.EXTRA_OUTPUT,output)
                        .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_READ_URI_PERMISSION);
                intent.setClipData(ClipData.newRawUri("capture",output));
                startActivityForResult(intent,PHOTO);
            }else{
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                        .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY,true),CODE_IMAGE);
            }
        }catch(IOException|RuntimeException e){
            discard(capture);capture=null;
            client.event("notice","text","无法打开相机或图片，请使用手动连接");
        }
    }

    private void discard(File file){
        if(file==null)return;
        try{Files.deleteIfExists(file.toPath());}
        catch(IOException e){client.event("notice","text","临时照片未清理，请清理应用缓存");}
    }

    private void readCode(int request,int result,Intent data){
        File photo=capture;
        capture=null;
        if(result!=RESULT_OK){discard(photo);return;}
        client.event("picking");
        io.execute(()->{
            try{
                Uri uri=request==PHOTO?CodePhoto.uri(this,photo):data.getData();
                Nearby.Peer peer=CodePhoto.read(this,uri);
                client.event("codePeer","host",peer.host(),"label",peer.label(),"fingerprint",peer.fingerprint());
            }catch(IOException|RuntimeException e){
                client.event("notice","text","未识别到随传连接码，请拍完整二维码或手动连接");
            }finally{discard(photo);client.event("picked");}
        });
    }

    private void select(List<Uri> uris){
        if(uris.isEmpty()||uris.size()>Transfer.MAX_ITEMS){
            client.event("notice","text","请选择 1 至 100 项本地文件");return;
        }
        client.event("picking");
        io.execute(()->{
            try{
                List<Transfer.Item> next=new ArrayList<>();
                for(Uri uri:uris){
                    if(uri==null||!"content".equals(uri.getScheme()))throw new IOException();
                    String name;
                    try(Cursor cursor=getContentResolver().query(uri,
                            new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
                        if(cursor==null||!cursor.moveToFirst()||cursor.isNull(0))throw new IOException();
                        name=cursor.getString(0);
                    }
                    next.add(new Transfer.Item(name,()->{
                        InputStream stream=getContentResolver().openInputStream(uri);
                        if(stream==null)throw new IOException("不能打开文件，请重新选择");
                        return stream;
                    }));
                }
                runOnUiThread(()->{
                    if(!busy&&!isDestroyed()){folder=null;files.clear();files.addAll(next);publishFiles();}
                });
            }catch(IOException|RuntimeException e){
                client.event("notice","text","无法读取所选文件，请重新选择");
            } finally {client.event("picked");}
        });
    }

    private FolderArchive.Directory tree(Uri root,String id) {
        return visitor->{
            Uri uri=DocumentsContract.buildChildDocumentsUriUsingTree(root,id);
            try(Cursor rows=getContentResolver().query(uri,new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,OpenableColumns.DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE},null,null,null)){
                if(rows==null)throw new IOException("无法读取所选文件夹");
                while(rows.moveToNext()){
                    String child=rows.getString(0),name=rows.getString(1);
                    if(DocumentsContract.Document.MIME_TYPE_DIR.equals(rows.getString(2)))
                        visitor.entry(name,tree(root,child),null);
                    else visitor.entry(name,null,()->getContentResolver().openInputStream(
                            DocumentsContract.buildDocumentUriUsingTree(root,child)));
                }
            }
        };
    }

    private void selectFolder(Uri uri){
        client.event("picking");
        io.execute(()->{
            try{
                Uri doc=DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri));
                try(Cursor c=getContentResolver().query(doc,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
                    if(c==null||!c.moveToFirst()||c.isNull(0))throw new IOException();
                    String name=c.getString(0)+".zip";
                    runOnUiThread(()->{
                        if(isDestroyed()||busy)return;
                        files.clear();folder=uri;archiveName=name;
                        client.event("chosen","names",Collections.singletonList(name),"folder",true);
                    });
                }
            }catch(Exception e){client.event("notice","text","无法读取文件夹，请重新选择");}
            finally{client.event("picked");}
        });
    }

    private static List<Uri> documents(Intent data){
        List<Uri> list=new ArrayList<>();
        ClipData clip=data.getClipData();
        if(clip!=null){
            if(clip.getItemCount()>Transfer.MAX_ITEMS)return Collections.emptyList();
            for(int i=0;i<clip.getItemCount();i++)
                list.add(clip.getItemAt(i).getUri());
        }else if(Intent.ACTION_SEND_MULTIPLE.equals(data.getAction())){
            ArrayList<Uri> streams=data.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if(streams!=null&&streams.size()<=Transfer.MAX_ITEMS)list.addAll(streams);
        }else{
            Uri uri=data.getData();
            if(uri==null)uri=data.getParcelableExtra(Intent.EXTRA_STREAM);
            if(uri!=null)list.add(uri);
        }
        return list;
    }

    private void draft(String kind,CharSequence value){
        if(value==null||value.length()>16384||value.toString().trim().isEmpty()){
            client.event("notice","text","请选择 1 至 16384 个字符的文字或链接");return;
        }
        client.event(kind,"text",value.toString());
    }

    private void acceptShare(Intent intent){
        if(!Intent.ACTION_SEND.equals(intent.getAction())&&!Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()))return;
        if(busy){client.event("notice","text","请等当前任务结束后再分享");return;}
        try {
            ClipData clip=intent.getClipData();
            if(Intent.ACTION_SEND.equals(intent.getAction())&&!intent.hasExtra(Intent.EXTRA_STREAM)
                    &&(clip==null||clip.getItemCount()==1&&clip.getItemAt(0).getUri()==null)){
                CharSequence text=intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if(text==null&&clip!=null)text=clip.getItemAt(0).getText();
                if(text!=null){draft("sharedText",text);return;}
            }
            select(documents(intent));
        }
        catch(RuntimeException e){client.event("notice","text","请分享本地照片或文件");}
    }

    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if(ready)acceptShare(intent);else shared=intent;
    }

    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==PHOTO||request==CODE_IMAGE){readCode(request,result,data);return;}
        if(result!=RESULT_OK||data==null)return;
        if(options.selected(request,data))return;
        if(request==PICK){select(documents(data));return;}
        if(request==FOLDER&&data.getData()!=null){selectFolder(data.getData());return;}
        if(request!=EXPORT||exporting==null||data.getData()==null)return;
        Uri dest=data.getData();
        Path file=exporting;
        exporting=null;
        if(!"content".equals(dest.getScheme()))return;
        client.event("notice","text","正在导出，请保持前台");
        io.execute(()->{
            try{
                try(OutputStream stream=getContentResolver().openOutputStream(dest,"wt")){
                    if(stream==null)throw new IOException();
                    Files.copy(file,stream);
                }
                client.event("notice","text","已导出 "+file.getFileName());
            }catch(IOException|RuntimeException e){client.event("notice","text","导出失败，收件箱原件已保留");}
        });
    }

    private void showInbox(){
        File[] list=inbox.toFile().listFiles(f->f.isFile()&&!f.getName().startsWith("."));
        if(list==null||list.length==0){client.event("notice","text","收件箱为空");return;}
        Arrays.sort(list,Comparator.comparingLong(File::lastModified).reversed());
        JsonArray arr=new JsonArray();
        for(File f:list){
            JsonObject o=new JsonObject();
            o.addProperty("name",f.getName());
            o.addProperty("size",f.length());
            arr.add(o);
            if(arr.size()>=200)break;
        }
        client.event("androidInbox","files",arr);
    }

    @Override public void onBackPressed(){
        handleBack();
    }

    private void handleBack(){
        if(!ready){finish();return;}
        web.evaluateJavascript("window.appBack()",result->{
            if(!"true".equals(result)){
                if(ongoing)moveTaskToBack(true);else finish();
            }
        });
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(code,permissions,grants);
        boolean ok=grants.length>0&&grants[0]==android.content.pm.PackageManager.PERMISSION_GRANTED;
        if(code==91)client.event("background","enabled",ok&&TransferService.available(this));
        if(code==91||code==92){
            options.publishState(false,"");
            if(code==92)client.event("notice","text",ok?"已开启通知权限":"通知权限未允许，可在系统设置中开启");
        }
    }
    private void registerWifiBinding(){
        try{
            android.net.ConnectivityManager cm=getSystemService(android.net.ConnectivityManager.class);
            if(cm==null)return;
            // Seed current Wi-Fi network immediately if already connected.
            for(android.net.Network net:cm.getAllNetworks()){
                android.net.NetworkCapabilities caps=cm.getNetworkCapabilities(net);
                if(caps!=null&&caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)){
                    wifiNetwork=net;break;
                }
            }
            wifiCallback=new android.net.ConnectivityManager.NetworkCallback(){
                @Override public void onAvailable(android.net.Network network){wifiNetwork=network;}
                @Override public void onLost(android.net.Network network){if(network.equals(wifiNetwork))wifiNetwork=null;}
            };
            cm.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                    .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build(),wifiCallback);
            Nearby.setSocketBinder(ds->{
                android.net.Network net=wifiNetwork;
                if(net!=null)try{net.bindSocket(ds);}catch(IOException|RuntimeException ignored){}
            });
            Lan.setLanSocketBinder(s->{
                android.net.Network net=wifiNetwork;
                if(net!=null)try{net.bindSocket(s);}catch(IOException|RuntimeException ignored){}
            });
        }catch(RuntimeException ignored){}
    }

    private void acquireMulticast(){
        try{
            if(multicastLock==null){
                android.net.wifi.WifiManager wm=getApplicationContext().getSystemService(android.net.wifi.WifiManager.class);
                if(wm!=null){
                    multicastLock=wm.createMulticastLock("AnyToss:discovery");
                    multicastLock.setReferenceCounted(false);
                }
            }
            if(multicastLock!=null&&!multicastLock.isHeld())multicastLock.acquire();
        }catch(RuntimeException ignored){}
    }
    private void releaseMulticast(){
        try{
            if(multicastLock!=null&&multicastLock.isHeld())multicastLock.release();
        }catch(RuntimeException ignored){}
    }
    @Override protected void onStart(){
        super.onStart();
        foreground=true;
        if(ready){
            options.publishState(false,"");
            if(presenceWanted){
                acquireMulticast();
                client.enablePresence(true,presenceAdvertise);
            }
            if(liveActive)sendBatteryStatus();
        }
    }
    private void systemTheme(Configuration config){
        client.event("systemTheme","dark",(config.uiMode&Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES);
    }
    @Override public void onConfigurationChanged(Configuration config){
        super.onConfigurationChanged(config);
        if(ready)systemTheme(config);
    }
    @Override protected void onStop(){
        foreground=false;
        if(ready)client.event("scanned");
        if(!isChangingConfigurations()&&!ongoing&&!liveActive){
            client.enablePresence(false,false);
            releaseMulticast();
            client.cancel();
        }
        super.onStop();
    }
    private void sendBatteryStatus(){
        Intent battery=registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level=-1;boolean charging=false;
        if(battery!=null){
            int cur=battery.getIntExtra(BatteryManager.EXTRA_LEVEL,-1);
            int scale=battery.getIntExtra(BatteryManager.EXTRA_SCALE,100);
            if(cur>=0&&scale>0)level=(int)Math.round(100.0*cur/scale);
            int st=battery.getIntExtra(BatteryManager.EXTRA_STATUS,-1);
            charging=st==BatteryManager.BATTERY_STATUS_CHARGING||st==BatteryManager.BATTERY_STATUS_FULL;
        }
        JsonObject status=new JsonObject();
        status.addProperty("type","status");
        status.addProperty("battery",level);
        status.addProperty("charging",charging);
        status.addProperty("platform","android");
        status.addProperty("name",Build.MODEL);
        status.addProperty("accessibility",RemoteAccessService.isRunning());
        status.addProperty("sdk",Build.VERSION.SDK_INT);
        client.sendLive(status);
    }

    private void attachClipboardWatcher(){
        detachClipboardWatcher();
        ClipboardManager cm=getSystemService(ClipboardManager.class);
        if(cm==null)return;
        clipListener=()->{
            if(!liveActive||!foreground||!hasWindowFocus())return;
            ClipData clip=cm.getPrimaryClip();
            if(clip==null||clip.getItemCount()==0)return;
            CharSequence text=clip.getItemAt(0).getText();
            if(text==null||text.length()==0||text.length()>65536)return;
            JsonObject msg=new JsonObject();
            msg.addProperty("type","clipboard");
            msg.addProperty("text",text.toString());
            client.sendLive(msg);
        };
        cm.addPrimaryClipChangedListener(clipListener);
    }

    private void detachClipboardWatcher(){
        if(clipListener!=null){
            ClipboardManager cm=getSystemService(ClipboardManager.class);
            if(cm!=null)cm.removePrimaryClipChangedListener(clipListener);
            clipListener=null;
        }
    }

    @Override protected void onDestroy(){
        ready=false;
        liveActive=false;
        if(wifiCallback!=null){
            try{getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(wifiCallback);}
            catch(RuntimeException ignored){}
            wifiCallback=null;
        }
        Nearby.setSocketBinder(null);
        Lan.setLanSocketBinder(null);
        releaseMulticast();
        NotificationShare.setLiveForwarder(null,null);
        detachClipboardWatcher();
        TransferService.end(this,client);
        updates.close();
        client.close();
        io.shutdownNow();
        web.destroy();
        super.onDestroy();
    }
}
