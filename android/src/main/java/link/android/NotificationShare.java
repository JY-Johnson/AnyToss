package link.android;

import android.app.*;
import android.content.*;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import com.google.gson.JsonObject;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import link.core.Client;

/** On-demand picker plus opt-in real-time forwarding only during an active authenticated Live Session. */
public final class NotificationShare extends NotificationListenerService {
    private static final String ALLOWED="notification-apps";
    private static WeakReference<NotificationShare> connected=new WeakReference<>(null);
    private static volatile Consumer<JsonObject> liveSink;
    private static volatile SharedPreferences livePrefs;
    private static final Map<String,Notification.Action> replyActions=new ConcurrentHashMap<>();
    private static final Pattern SENSITIVE=Pattern.compile(
            "验证码|校验码|动态码|安全码|密码|口令|登录|一次性|\\botp\\b|passcode|password|verification|sign.in|login|\\d{4,}",
            Pattern.CASE_INSENSITIVE);

    static void setLiveForwarder(Consumer<JsonObject> sink,SharedPreferences prefs){
        liveSink=sink;
        livePrefs=prefs;
        if(sink==null)replyActions.clear();
    }

    @Override public void onListenerConnected(){connected=new WeakReference<>(this);}
    @Override public void onListenerDisconnected(){if(connected.get()==this)connected.clear();replyActions.clear();}
    @Override public void onDestroy(){if(connected.get()==this)connected.clear();replyActions.clear();super.onDestroy();}

    @Override public void onNotificationPosted(StatusBarNotification sbn){
        Consumer<JsonObject> sink=liveSink;
        SharedPreferences prefs=livePrefs;
        if(sink==null||prefs==null||sbn==null)return;
        Set<String> allowed=prefs.getStringSet(ALLOWED,Collections.emptySet());
        if(allowed.isEmpty()||!allowed.contains(sbn.getPackageName()))return;
        if(!eligibleContext(this,sbn))return;
        Notification n=sbn.getNotification();
        if(n.visibility==Notification.VISIBILITY_PRIVATE)n=n.publicVersion;
        if(n==null||n.visibility==Notification.VISIBILITY_SECRET||n.extras==null)return;
        CharSequence title=n.extras.getCharSequence(Notification.EXTRA_TITLE,"");
        CharSequence text=n.extras.getCharSequence(Notification.EXTRA_TEXT,"");
        String content=(title+"\n"+text).trim();
        if(content.isEmpty()||content.length()>2048||SENSITIVE.matcher(content).find())return;
        Notification.Action reply=findReplyAction(n);
        if(reply!=null&&sbn.getKey()!=null)replyActions.put(sbn.getKey(),reply);
        JsonObject msg=new JsonObject();
        msg.addProperty("type","notification");
        msg.addProperty("key",sbn.getKey()==null?"":sbn.getKey());
        msg.addProperty("app",sbn.getPackageName());
        msg.addProperty("title",title.toString());
        msg.addProperty("text",text.toString());
        msg.addProperty("canReply",reply!=null);
        msg.addProperty("removed",false);
        sink.accept(msg);
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn){
        if(sbn!=null&&sbn.getKey()!=null)replyActions.remove(sbn.getKey());
        Consumer<JsonObject> sink=liveSink;
        if(sink==null||sbn==null||sbn.getKey()==null)return;
        JsonObject msg=new JsonObject();
        msg.addProperty("type","notification");
        msg.addProperty("key",sbn.getKey());
        msg.addProperty("app",sbn.getPackageName());
        msg.addProperty("removed",true);
        sink.accept(msg);
    }

    private static Notification.Action findReplyAction(Notification n){
        if(n.actions==null)return null;
        for(Notification.Action action:n.actions){
            if(action!=null&&action.actionIntent!=null&&action.getRemoteInputs()!=null&&action.getRemoteInputs().length>0)
                return action;
        }
        return null;
    }

    static boolean handleRemoteAction(Context context,String key,String action,String replyText){
        NotificationShare service=connected.get();
        if(service==null||key==null||key.isEmpty())return false;
        if("dismiss".equals(action)){
            try{service.cancelNotification(key);replyActions.remove(key);return true;}
            catch(RuntimeException e){return false;}
        }
        if("reply".equals(action)&&replyText!=null&&!replyText.trim().isEmpty()&&replyText.length()<=1024){
            Notification.Action act=replyActions.get(key);
            if(act==null||act.actionIntent==null||act.getRemoteInputs()==null||act.getRemoteInputs().length==0)return false;
            try{
                Intent fill=new Intent();
                Bundle bundle=new Bundle();
                for(RemoteInput ri:act.getRemoteInputs())bundle.putCharSequence(ri.getResultKey(),replyText);
                RemoteInput.addResultsToIntent(act.getRemoteInputs(),fill,bundle);
                act.actionIntent.send(context,0,fill);
                return true;
            }catch(PendingIntent.CanceledException|RuntimeException e){return false;}
        }
        return false;
    }

    private static void systemSettings(Activity host,Client client){
        try{host.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));}
        catch(RuntimeException e){client.event("notice","text","请在系统设置中管理「通知使用权」");}
    }

    private static StatusBarNotification[] active(Activity host,Client client){
        if(host.getSystemService(KeyguardManager.class).isDeviceLocked())return null;
        NotificationShare service=connected.get();
        if(service!=null)try{
            StatusBarNotification[] result=service.getActiveNotifications();
            if(result!=null)return result;
        }catch(RuntimeException ignored){/* The system may have disconnected the listener. */}
        new AlertDialog.Builder(host).setTitle("通知使用权")
                .setMessage("系统授权允许随传访问全部通知。随传仅对白名单应用提供通知分享与协同，过滤验证码与密码，并可随时撤销权限。")
                .setPositiveButton("打开设置",(d,i)->systemSettings(host,client))
                .setNegativeButton("取消",null).show();
        return null;
    }

    private static boolean eligibleContext(Context ctx,StatusBarNotification entry){
        if(entry==null||!android.os.Process.myUserHandle().equals(entry.getUser())
                ||ctx.getPackageName().equals(entry.getPackageName()))return false;
        Notification n=entry.getNotification();
        return n!=null&&n.visibility!=Notification.VISIBILITY_SECRET
                &&(n.flags&Notification.FLAG_GROUP_SUMMARY)==0&&!entry.isOngoing();
    }

    private static boolean eligible(Activity host,StatusBarNotification entry){
        return eligibleContext(host,entry);
    }

    static void settings(Activity host,Client client,SharedPreferences prefs){
        Set<String> allowed=prefs.getStringSet(ALLOWED,Collections.emptySet());
        Set<String> packages=new TreeSet<>(allowed);
        StatusBarNotification[] notifications=active(host,client);
        if(notifications==null)return;
        for(StatusBarNotification entry:notifications)if(eligible(host,entry))packages.add(entry.getPackageName());
        String[] apps=packages.toArray(new String[0]);
        boolean[] checked=new boolean[apps.length];
        for(int i=0;i<apps.length;i++)checked[i]=allowed.contains(apps[i]);
        AlertDialog.Builder dialog=new AlertDialog.Builder(host).setTitle("允许协同/分享通知的应用")
                .setNeutralButton("系统权限",(d,i)->systemSettings(host,client))
                .setNegativeButton("取消",null);
        if(apps.length==0)dialog.setMessage("请在目标应用收到普通通知后，再来选择。");
        else dialog.setMultiChoiceItems(apps,checked,(d,i,on)->checked[i]=on)
                .setPositiveButton("保存",(d,i)->{
                    Set<String> selected=new HashSet<>();
                    for(int k=0;k<apps.length;k++)if(checked[k])selected.add(apps[k]);
                    prefs.edit().putStringSet(ALLOWED,selected).apply();
                    client.event("notice","text","已允许 "+selected.size()+" 个应用参与通知分享与实时同步");
                });
        dialog.show();
    }

    static void choose(Activity host,Client client,SharedPreferences prefs){
        Set<String> allowed=prefs.getStringSet(ALLOWED,Collections.emptySet());
        if(allowed.isEmpty()){settings(host,client,prefs);return;}
        StatusBarNotification[] notifications=active(host,client);
        if(notifications==null)return;
        List<String> choices=new ArrayList<>();
        for(StatusBarNotification entry:notifications){
            if(!eligible(host,entry)||!allowed.contains(entry.getPackageName()))continue;
            Notification n=entry.getNotification();
            if(n.visibility==Notification.VISIBILITY_PRIVATE)n=n.publicVersion;
            if(n==null||n.visibility==Notification.VISIBILITY_SECRET||n.extras==null)continue;
            CharSequence title=n.extras.getCharSequence(Notification.EXTRA_TITLE,"");
            CharSequence text=n.extras.getCharSequence(Notification.EXTRA_TEXT,"");
            String content=(title+"\n"+text).trim();
            if(content.isEmpty()||content.length()>2048||SENSITIVE.matcher(content).find())continue;
            choices.add(entry.getPackageName()+"\n"+content);
            if(choices.size()>=50)break;
        }
        if(choices.isEmpty()){
            client.event("notice","text","已选应用没有可分享的公开通知，已过滤私密和疑似验证码内容");return;
        }
        new AlertDialog.Builder(host).setTitle("选择一条填入发送框")
                .setItems(choices.toArray(new String[0]),(d,i)->{
                    if(connected.get()!=null&&!host.getSystemService(KeyguardManager.class).isDeviceLocked())
                        client.event("sharedText","text",choices.get(i));
                }).setNegativeButton("取消",null).show();
    }
}
