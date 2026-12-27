package com.christorng.androidcodextools;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import androidx.annotation.Keep;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Map;

/**
 * Android-only interoperability layer. The original SecureStore, Scheduler,
 * ScheduleConfig, receivers and jobs are compiled from the pinned legacy source.
 * Never clears the original preferences as part of migration.
 */
@Keep
public final class LegacyBridge {
    private static final String TAG="CodexCreditsMigration";
    private LegacyBridge(){}

    @Keep
    public static String exportLegacy(Context c){
        try {
            SharedPreferences p=c.getSharedPreferences("app",Context.MODE_PRIVATE);
            JSONObject prefs=new JSONObject();
            for(Map.Entry<String,?> item:p.getAll().entrySet()){
                Object value=item.getValue();
                if(value instanceof String || value instanceof Number || value instanceof Boolean)
                    prefs.put(item.getKey(),value);
            }
            JSONObject tokens=new JSONObject();
            SecureStore secure=new SecureStore(c);
            for(String key:new String[]{"access_token","refresh_token","account_id","expires_at_ms"}){
                String v=secure.get(key);
                if(v!=null)tokens.put(key,v);
            }
            return new JSONObject().put("prefs",prefs).put("tokens",tokens).toString();
        }catch(Exception e){
            Log.e(TAG,"exportLegacy failed",e);
            throw new IllegalStateException("Legacy migration cannot read previous data",e);
        }
    }

    // The legacy Android scheduler and the Tauri UI must share a single
    // authoritative token store. Do not run a second Rust refresh-token flow.
    private static String currentNativeSession(Context c) throws Exception {
        SecureStore s=new SecureStore(c);
        String access=s.get("access_token");
        String account=s.get("account_id");
        String expires=s.get("expires_at_ms");
        if(access==null || access.isEmpty() || account==null || account.isEmpty() || expires==null)
            throw new IllegalStateException("Android credentials are incomplete; sign in again");
        JSONObject value=new JSONObject()
            .put("access_token",access)
            .put("account_id",account)
            .put("expires_at",Long.parseLong(expires)/1000L);
        String refresh=s.get("refresh_token");
        if(refresh!=null&&!refresh.isEmpty())value.put("refresh_token",refresh);
        return value.toString();
    }

    private static String authFailure(Exception e){
        String message=e.getMessage()==null?"":e.getMessage();
        if(message.contains("HTTP 401"))return "OAuth HTTP 401: 請重新登入";
        if(message.contains("HTTP 400"))return "OAuth HTTP 400: 授權碼可能已失效，請重新登入";
        // Keep diagnostics short; never print credentials or authorization codes.
        if(message.length()>160)message=message.substring(0,160);
        return e.getClass().getSimpleName()+": "+message;
    }

    @Keep
    public static synchronized String exchangeAuthCode(Context c,String payload){
        try {
            JSONObject args=new JSONObject(payload);
            new CodexClient(c).exchangeCode(args.getString("code"),
                args.getString("verifier"),args.getString("redirect"));
            return currentNativeSession(c);
        }catch(Exception e){
            try{return new JSONObject().put("error",authFailure(e)).toString();}
            catch(Exception ignored){return "{}";}
        }
    }

    @Keep
    public static synchronized String validNativeSession(Context c){
        try {
            new CodexClient(c).validAccessToken();
            return currentNativeSession(c);
        }catch(Exception e){
            try{return new JSONObject().put("error",authFailure(e)).toString();}
            catch(Exception ignored){return "{}";}
        }
    }

    static JSONObject quotaJson(Scheduler.Snapshot s) throws Exception {
        if(s.lastCheckMs<=0)return null;
        return new JSONObject()
            .put("five_hour",s.primaryActive?s.primaryUsed:JSONObject.NULL)
            .put("weekly",s.secondaryActive?s.secondaryUsed:JSONObject.NULL)
            .put("five_reset",s.primaryActive&&s.primaryResetMs>0?
                java.time.Instant.ofEpochMilli(s.primaryResetMs).toString():JSONObject.NULL)
            .put("weekly_reset",s.secondaryActive&&s.secondaryResetMs>0?
                java.time.Instant.ofEpochMilli(s.secondaryResetMs).toString():JSONObject.NULL)
            .put("plan",s.plan).put("allowed",s.allowed).put("limit_reached",s.limitReached)
            .put("primary_confirmed",s.primaryConfirmed)
            .put("checked_at",java.time.Instant.ofEpochMilli(s.lastCheckMs).toString());
    }

    @Keep public static String syncStatus(Context c){return DeviceSync.status(c);}
    @Keep public static String syncNow(Context c){return DeviceSync.syncNow(c);}
    @Keep public static String syncHistory(Context c,String payload){return DeviceSync.syncHistory(c,payload);}
    @Keep public static String syncConfigure(Context c,String payload){return DeviceSync.configure(c,payload);}
    @Keep public static String syncDisable(Context c){return DeviceSync.disable(c);}
    @Keep public static String nativeTrigger(Context c){
        try{
            CodexClient cli=new CodexClient(c);
            cli.triggerMinimal(true);
            Thread.sleep(2000L);
            CodexClient.Quota q=cli.getQuota();
            Scheduler.observeForegroundQuota(c,cli,q);
            DeviceSync.afterSample(c);
            boolean confirmed=Scheduler.snapshot(c).primaryConfirmed;
            return new JSONObject().put("ok",true).put("outcome",confirmed?"started":"pending").toString();
        }catch(Exception e){
            try{return new JSONObject().put("ok",false).put("error",authFailure(e)).toString();}
            catch(Exception ignored){return "{}";}
        }
    }

    @Keep
    public static String nativeUsage(Context c){
        try {
            CodexClient cli=new CodexClient(c);
            if(DeviceSync.beforeForeground(c)||Scheduler.snapshot(c).lastCheckMs<=0){
                Scheduler.observeForegroundQuota(c,cli,cli.getQuota());
                DeviceSync.afterSample(c);
            }
            JSONObject result=quotaJson(Scheduler.snapshot(c));
            return result.toString();
        }catch(Exception e){
            try{return new JSONObject().put("error",authFailure(e)).toString();}
            catch(Exception ignored){return "{}";}
        }
    }

    @Keep
    public static String nativeCredits(Context c){
        try {
            JSONObject cached=Scheduler.syncCredits(c);
            if(!DeviceSync.follower(c)||CreditSyncState.observed(cached)<=0){
                Scheduler.refreshResetCredits(c,new CodexClient(c),true);
                cached=Scheduler.syncCredits(c);
                DeviceSync.afterSample(c);
            }
            if(cached==null)throw new IllegalStateException("尚無 Banked Reset 官方觀測");
            return cached.toString();
        }catch(Exception e){
            try{return new JSONObject().put("error",authFailure(e)).toString();}
            catch(Exception ignored){return "{}";}
        }
    }

    @Keep
    public static String readCredential(Context c,String key){
        return new SecureStore(c).get("cc2_"+key);
    }
    @Keep
    public static String writeCredential(Context c,String key,String data){
        try { new SecureStore(c).put("cc2_"+key,data); return "ok"; }
        catch(Exception e){throw new IllegalStateException("Secure credential write failed",e);}
    }
    @Keep
    public static String deleteCredential(Context c,String key){
        try { new SecureStore(c).put("cc2_"+key,null); return "ok"; }
        catch(Exception e){throw new IllegalStateException("Secure credential removal failed",e);}
    }
    @Keep
    public static String syncAuth(Context c,String data){
        try{
            JSONObject value=new JSONObject(data);
            SecureStore secure=new SecureStore(c);
            secure.put("access_token",value.getString("access_token"));
            if(value.has("refresh_token")&&!value.isNull("refresh_token"))
                secure.put("refresh_token",value.getString("refresh_token"));
            DeviceSync.accountChanged(c,value.getString("account_id"));
            secure.put("account_id",value.getString("account_id"));
            secure.put("expires_at_ms",Long.toString(value.getLong("expires_at")*1000L));
            // A first-time login may happen after MainActivity.onCreate. Without this,
            // the native sampling job remains absent until the next app restart.
            Scheduler.ensureQuotaSampling(c);
            return "ok";
        }catch(Exception e){throw new IllegalStateException("Legacy auth synchronization failed",e);}
    }
    @Keep
    public static String clearAuth(Context c){
        try{
            SecureStore s=new SecureStore(c);
            DeviceSync.accountChanged(c,"");
            for(String key:new String[]{"access_token","refresh_token","account_id","expires_at_ms"})
                s.put(key,null);
            Scheduler.cancelArmedBankedReset(c);
            return "ok";
        }catch(Exception e){throw new IllegalStateException("Legacy auth removal failed",e);}
    }
    @Keep
    public static String openUrl(Context c,String url){
        Intent intent=new Intent(Intent.ACTION_VIEW,Uri.parse(url));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(intent);
        return "ok";
    }
    @Keep
    public static String setUiLanguage(Context c,String value){
        if(!"system".equals(value)&&!"zh-TW".equals(value)&&!"en".equals(value))
            throw new IllegalArgumentException("Unsupported UI language");
        if(!Scheduler.prefs(c).edit().putString("ui_language",value).commit())
            throw new IllegalStateException("Language preference save failed");
        AndroidNotifications.ensureChannel(c);
        return "ok";
    }
    @Keep
    public static String syncSettings(Context c,String json){
        try {
            JSONObject s=new JSONObject(json);
            SharedPreferences p=c.getSharedPreferences("app",Context.MODE_PRIVATE);
            SharedPreferences.Editor e=p.edit();
            String mode=s.optString("mode","off");
            String legacyMode="auto".equals(mode)?"auto_reset":mode;
            if(!"off".equals(legacyMode)&&!"auto_reset".equals(legacyMode)&&!"custom".equals(legacyMode))
                throw new IllegalArgumentException("Unsupported scheduling mode");
            String oldMode=Scheduler.mode(c);
            int oldSampling=Scheduler.samplingMinutes(c);
            e.putString("scheduler_mode",legacyMode);
            e.remove("scheduler_enabled");
            e.putInt("sample_interval_minutes",s.optInt("sampling_minutes",10));
            e.putInt("history_retention_days",Math.max(1,Math.min(3650,s.optInt("retention_days",8))));
            e.putString("theme_mode",s.optString("theme","system"));
            e.putBoolean("android_notifications_enabled",s.optBoolean("native_notify_enabled",true));
            e.putString("ntfy_url",s.optString("ntfy_topic",""));
            String oldWeekly=p.getString("schedule_weekly_v2","");
            String newWeekly=convertRules(s.optJSONArray("rules")).toString();
            String policy=s.optString("missed_anchor_policy","next_slot");
            if(!"at_reset".equals(policy)&&!"next_slot".equals(policy)&&!"skip_today".equals(policy))
                throw new IllegalArgumentException("Unsupported missed-anchor policy");
            String oldPolicy=p.getString("missed_anchor_policy","next_slot");
            e.putString("missed_anchor_policy",policy);
            e.putString("schedule_weekly_v2",newWeekly);

            JSONObject converted=new JSONObject();
            JSONObject overrides=s.optJSONObject("overrides");
            if(overrides!=null){
                for(java.util.Iterator<String> dates=overrides.keys();dates.hasNext();){
                    String date=dates.next();
                    JSONObject o=overrides.optJSONObject(date);
                    if(o!=null)converted.put(date,new JSONObject()
                        .put("enabled",o.optBoolean("enabled"))
                        .put("rules",convertRules(o.optJSONArray("rules")))
                        .put("resumeAutoCount",o.has("resume_auto_count") && !o.isNull("resume_auto_count") ? o.optInt("resume_auto_count") : JSONObject.NULL));
                }
            }
            String oldOverrides=p.getString("schedule_day_overrides_v2","");
            e.putString("schedule_day_overrides_v2",converted.toString());
            if(!e.commit())throw new IllegalStateException("SharedPreferences commit failed");
            boolean planChanged=!oldMode.equals(legacyMode)||!oldPolicy.equals(policy)
                    ||!oldWeekly.equals(newWeekly)||!oldOverrides.equals(converted.toString());
            if(planChanged){
                Scheduler.resetPlannedSchedule(c);
                Scheduler.setMode(c,legacyMode);
            }else Scheduler.repairBackgroundSchedule(c);
            if(oldSampling!=Scheduler.samplingMinutes(c))Scheduler.scheduleQuotaSampling(c);
            else Scheduler.ensureQuotaSampling(c);
            return "ok";
        }catch(Exception ex){throw new IllegalStateException("Legacy scheduler synchronization failed",ex);}
    }
    static JSONArray convertRules(JSONArray rules){
        JSONArray out=new JSONArray();
        if(rules==null)return out;
        for(int i=0;i<rules.length();i++){
            JSONObject r=rules.optJSONObject(i);
            if(r==null)continue;
            JSONArray days=r.optJSONArray("days");
            StringBuilder bits=new StringBuilder();
            for(int d=0;d<7;d++)bits.append(days==null || days.optBoolean(d,true)?'1':'0');
            try{
                out.put(new JSONObject().put("id",r.optString("id",""))
                    .put("enabled",r.optBoolean("enabled",true))
                    .put("hour",r.optInt("hour",6))
                    .put("minute",r.optInt("minute",0))
                    .put("autoCount",r.optInt("auto_count",0))
                     .put("startKind",r.optString("start_kind","anchor"))
                    .put("days",bits.toString()));
            }catch(Exception ignored){}
        }
        return out;
    }
    @Keep
    public static String platformStatus(Context c){
        try{
            android.os.PowerManager power=(android.os.PowerManager)
                c.getSystemService(Context.POWER_SERVICE);
            boolean exempt=power!=null && power.isIgnoringBatteryOptimizations(c.getPackageName());
            android.app.ActivityManager activity=(android.app.ActivityManager)c.getSystemService(Context.ACTIVITY_SERVICE);
            return new JSONObject()
                .put("exact_alarm",Scheduler.canExact(c))
                .put("exact_alarm_supported",android.os.Build.VERSION.SDK_INT>=31)
                .put("background_restricted",android.os.Build.VERSION.SDK_INT>=28&&activity!=null?
                    activity.isBackgroundRestricted():JSONObject.NULL)
                .put("power_save",power!=null&&power.isPowerSaveMode())
                .put("last_alarm_received",Scheduler.lastAlarmReceived(c))
                .put("last_backup_received",Scheduler.lastBackupReceived(c))
                .put("last_sampling_ms",Scheduler.lastSamplingAttempt(c))
                .put("sampling_job_pending",Scheduler.samplingJobPending(c))
                .put("backup_job_pending",Scheduler.backupJobPending(c))
                .put("usage",new CodexClient(c).signedIn()?quotaJson(Scheduler.snapshot(c)):JSONObject.NULL)
                .put("credits",new CodexClient(c).signedIn()?Scheduler.syncCredits(c):JSONObject.NULL)
                .put("global",UsageHistory.portableGlobal(c))
                .put("sync_plan",DeviceSync.enabled(c)?Scheduler.syncScheduler(c).optJSONObject("plan"):JSONObject.NULL)
                .put("battery_exempt",exempt)
                .put("next_alarm_ms",Scheduler.next(c))
                .put("next_alarm_reason",Scheduler.nextReason(c))
                .put("next_event_kind",Scheduler.prefs(c).getString("next_event_kind","auto"))
                .put("next_event_auto_count",Scheduler.prefs(c).getInt("next_event_auto_count",0))
                .put("projected_busy_until_ms",Scheduler.projectedBusyUntilMs(c))
                .toString();
        }catch(Exception e){throw new IllegalStateException("Android platform state unavailable",e);}
    }
    @Keep
    public static String openSystemSettings(Context c,String kind){
        Intent i;
        switch(kind){
            case "exact": i=Scheduler.exactSettings(c); break;
            case "battery": i=new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS); break;
            case "app": i=new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:"+c.getPackageName())); break;
            default: throw new IllegalArgumentException("Unsupported settings destination");
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try{c.startActivity(i);}
        catch(android.content.ActivityNotFoundException | SecurityException e){
            Intent fallback=new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:"+c.getPackageName()));
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(fallback);
        }
        return "ok";
    }
    @Keep
    public static String armBanked(Context c,String action){
        if(action.startsWith("arm:"))Scheduler.armBankedReset(c,action.substring(4));
        else if("cancel".equals(action))Scheduler.cancelArmedBankedReset(c);
        else throw new IllegalArgumentException("Invalid Banked Reset action");
        return "ok";
    }
    @Keep
    public static String consumeBanked(Context c,String partial,String creditId){
        return Boolean.toString(Scheduler.consumeResetCreditForUi(c,Boolean.parseBoolean(partial),creditId));
    }
    @Keep
    public static String bankedArmed(Context c){
        return Boolean.toString(Scheduler.isBankedResetArmed(c));
    }
}