package link.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import com.google.gson.JsonArray;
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

    static boolean isConnected(){return connected.get()!=null;}
    static int allowedCount(SharedPreferences prefs){
        return prefs==null?0:prefs.getStringSet(ALLOWED,Collections.emptySet()).size();
    }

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

    private static StatusBarNotification[] activeSilent(Activity host){
        if(host.getSystemService(KeyguardManager.class).isDeviceLocked())return null;
        NotificationShare service=connected.get();
        if(service!=null)try{
            return service.getActiveNotifications();
        }catch(RuntimeException ignored){}
        return null;
    }

    private static boolean eligibleContext(Context ctx,StatusBarNotification entry){
        if(entry==null||!android.os.Process.myUserHandle().equals(entry.getUser())
                ||ctx.getPackageName().equals(entry.getPackageName()))return false;
        Notification n=entry.getNotification();
        return n!=null&&n.visibility!=Notification.VISIBILITY_SECRET
                &&(n.flags&Notification.FLAG_GROUP_SUMMARY)==0&&!entry.isOngoing();
    }

    private static String appLabel(PackageManager pm,String pkg){
        try{
            CharSequence l=pm.getApplicationLabel(pm.getApplicationInfo(pkg,0));
            if(l!=null&&l.length()>0)return l.toString();
        }catch(Exception ignored){}
        return pkg;
    }

    static void publishApps(Activity host,Client client,SharedPreferences prefs){
        Set<String> allowed=new HashSet<>(prefs.getStringSet(ALLOWED,Collections.emptySet()));
        Set<String> packages=new TreeSet<>(allowed);
        StatusBarNotification[] notifications=activeSilent(host);
        boolean ok=notifications!=null;
        if(notifications!=null){
            for(StatusBarNotification entry:notifications)
                if(eligibleContext(host,entry))packages.add(entry.getPackageName());
        }
        PackageManager pm=host.getPackageManager();
        JsonArray apps=new JsonArray();
        for(String pkg:packages){
            JsonObject o=new JsonObject();
            o.addProperty("pkg",pkg);
            o.addProperty("label",appLabel(pm,pkg));
            o.addProperty("allowed",allowed.contains(pkg));
            apps.add(o);
        }
        client.event("androidNotifApps","connected",ok,"apps",apps);
    }

    static void saveApps(Client client,SharedPreferences prefs,Set<String> selected){
        Set<String> clean=new HashSet<>();
        for(String s:selected)if(s!=null&&!s.isEmpty()&&s.length()<=256)clean.add(s);
        prefs.edit().putStringSet(ALLOWED,clean).apply();
        client.event("notice","text","已允许 "+clean.size()+" 个应用参与通知分享与实时同步");
    }

    static void publishMessages(Activity host,Client client,SharedPreferences prefs){
        Set<String> allowed=prefs.getStringSet(ALLOWED,Collections.emptySet());
        StatusBarNotification[] notifications=activeSilent(host);
        boolean ok=notifications!=null;
        PackageManager pm=host.getPackageManager();
        JsonArray items=new JsonArray();
        if(notifications!=null&&!allowed.isEmpty()){
            for(StatusBarNotification entry:notifications){
                if(!eligibleContext(host,entry)||!allowed.contains(entry.getPackageName()))continue;
                Notification n=entry.getNotification();
                if(n.visibility==Notification.VISIBILITY_PRIVATE)n=n.publicVersion;
                if(n==null||n.visibility==Notification.VISIBILITY_SECRET||n.extras==null)continue;
                CharSequence title=n.extras.getCharSequence(Notification.EXTRA_TITLE,"");
                CharSequence text=n.extras.getCharSequence(Notification.EXTRA_TEXT,"");
                String content=(title+"\n"+text).trim();
                if(content.isEmpty()||content.length()>2048||SENSITIVE.matcher(content).find())continue;
                JsonObject o=new JsonObject();
                o.addProperty("app",entry.getPackageName());
                o.addProperty("label",appLabel(pm,entry.getPackageName()));
                o.addProperty("content",content);
                items.add(o);
                if(items.size()>=50)break;
            }
        }
        client.event("androidNotifMessages","connected",ok,"allowedCount",allowed.size(),"items",items);
    }
}
