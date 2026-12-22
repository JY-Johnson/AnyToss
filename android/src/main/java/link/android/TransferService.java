package link.android;

import android.app.*;
import android.content.*;
import android.os.*;
import link.core.Client;
import java.lang.ref.WeakReference;

/** Keeps only the user-started operation active. Never starts on boot or restarts a stopped session. */
public final class TransferService extends Service {
    private static final String CHANNEL="transfers";
    private static final int ID=31;
    private static WeakReference<Client> owner=new WeakReference<>(null);
    private static String status="正在准备传输";
    private static int generation;
    private int running;
    private static TransferService active;
    private PowerManager.WakeLock lock;

    static boolean available(Context context){
        NotificationManager manager=context.getSystemService(NotificationManager.class);
        NotificationChannel channel=manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled()&&(channel==null||channel.getImportance()!=NotificationManager.IMPORTANCE_NONE);
    }
    static boolean begin(Activity activity,Client client){
        if(owner.get()!=null||!available(activity))return false;
        status="正在准备传输";
        owner=new WeakReference<>(client);
        try{
            if(activity.startForegroundService(new Intent(activity,TransferService.class)
                    .putExtra("generation",++generation))==null){owner.clear();return false;}
            return true;
        }catch(RuntimeException e){owner.clear();return false;}
    }
    static void update(Client client,String text){
        if(owner.get()!=client||text.equals(status))return;
        status=text;
        if(active!=null&&active.running==generation)active.refresh();
    }
    static void end(Context context,Client client){
        if(owner.get()!=client)return;
        owner.clear();
        // If the transfer finished before onStartCommand, let it promote and stop itself.
        if(active!=null&&active.running==generation)context.stopService(new Intent(context,TransferService.class));
    }
    private Notification notification(){
        int flags=PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP),flags);
        PendingIntent stop=PendingIntent.getService(this,generation,new Intent(this,TransferService.class)
                .setAction("stop").putExtra("generation",generation),flags);
        return new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("AnyToss · 随传").setContentText(status).setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).setOngoing(true)
                .addAction(new Notification.Action.Builder(null,"停止",stop).build()).build();
    }
    @Override public void onCreate(){
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL,"传输和协同任务",NotificationManager.IMPORTANCE_LOW));
        active=this;
        lock=getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"AnyToss:transfer");
        lock.setReferenceCounted(false);
    }
    private boolean refresh(){
        try{
            startForeground(ID,notification());
            if(available(this))return true;
        }catch(RuntimeException ignored){/* e.g. foreground service timeout exhausted */}
        Client c=owner.get();
        if(c!=null)c.event("notice","text","后台传输不可用，已停止任务。请保持前台重试");
        stopTask();
        return false;
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        running=generation;
        if(!refresh())return START_NOT_STICKY;
        if(owner.get()==null||intent==null||("stop".equals(intent.getAction())
                &&intent.getIntExtra("generation",-1)==generation))stopTask();
        else if(!lock.isHeld())lock.acquire(30*60*1000L);
        return START_NOT_STICKY;
    }
    private void stopTask(){
        Client c=owner.get();
        if(c!=null)c.cancel();
        owner.clear();stopSelf();
    }
    @Override public void onTimeout(int startId,int type){stopTask();}
    @Override public void onDestroy(){
        if(active==this)active=null;
        if(running==generation&&owner.get()!=null){
            Client c=owner.get();
            owner.clear();
            if(c!=null)c.cancel();
        }
        if(lock!=null&&lock.isHeld())lock.release();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent i){return null;}
}
