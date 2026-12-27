package com.christorng.androidcodextools;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Only active while executing a user-selected, scheduled quota action.
 * Network work can exceed BroadcastReceiver's short execution lifetime.
 * The alarm's independent backup Job remains available if OS denies launch.
 */
public final class AlarmWorkService extends Service {
    private static final String CHANNEL="codex_schedule_execution";
    private static final int NOTIFICATION_ID=21003;
    private boolean working=false;
    private volatile int latestStartId;

    @Override public IBinder onBind(Intent intent){return null;}

    @Override public int onStartCommand(Intent intent,int flags,int startId){
        latestStartId=startId;
        NotificationManager nm=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
        if(Build.VERSION.SDK_INT>=26){
            NotificationChannel channel=new NotificationChannel(CHANNEL,UiLocale.text(this,"排程執行中"),NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
        Notification.Builder builder=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,CHANNEL):
            new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Codex Credits").setContentText(UiLocale.text(this,"正在執行已設定的排程"))
            .setOngoing(true).setShowWhen(false).setOnlyAlertOnce(true);
        try{startForeground(NOTIFICATION_ID,builder.build());}
        catch(RuntimeException e){
            Scheduler.enqueueImmediateAlarmJob(this,intent==null?0:intent.getLongExtra("expected_when",0));
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if(working)return START_NOT_STICKY;
        final long expected=intent==null?0:intent.getLongExtra("expected_when",0);
        if(expected<=0){stopForeground(STOP_FOREGROUND_REMOVE);stopSelf(startId);return START_NOT_STICKY;}
        working=true;
        new Thread(()->{
            PowerManager.WakeLock lock=null;
            try{
                PowerManager pm=(PowerManager)getSystemService(POWER_SERVICE);
                if(pm!=null){
                    lock=pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"CodexCredits:ScheduledAction");
                    lock.setReferenceCounted(false);
                    lock.acquire(180_000L);
                }
                Scheduler.onAlarm(getApplicationContext(),expected,"Android 鬧鐘前景工作");
            }catch(Throwable t){
                Scheduler.note(getApplicationContext(),"排程工作失敗："+t.getClass().getSimpleName());
                Scheduler.enqueueImmediateAlarmJob(this,expected);
            }finally{
                if(lock!=null&&lock.isHeld())lock.release();
                new android.os.Handler(getMainLooper()).post(()->{
                    working=false;
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf(latestStartId);
                });
            }
        },"codex-scheduled-action").start();
        return START_NOT_STICKY;
    }
}
