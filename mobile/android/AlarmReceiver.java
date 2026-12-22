package com.christorng.androidcodextools;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public class AlarmReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c,Intent i){
        final long expected=i.getLongExtra("expected_when",Scheduler.next(c));
        if(!Scheduler.isCurrentDueEvent(c,expected))return;
        Scheduler.markAlarmReceived(c);
        // Never keep goAsync() open during multi-stage HTTP calls. Android
        // permits a foreground service for a user-specified exact alarm.
        if(Scheduler.canExact(c)){
            try{
                Intent work=new Intent(c,AlarmWorkService.class).putExtra("expected_when",expected);
                if(Build.VERSION.SDK_INT>=26)c.startForegroundService(work);
                else c.startService(work);
                return;
            }catch(RuntimeException denied){
                Scheduler.note(c,"系統未允許直接排程工作，改交保底 Job");
            }
        }
        Scheduler.enqueueImmediateAlarmJob(c,expected);
    }
}
