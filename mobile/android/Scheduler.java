package com.christorng.androidcodextools;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.os.PersistableBundle;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.json.JSONObject;
import org.json.JSONArray;

final class Scheduler {
    static final String PREFS="app";
    static final String KEY_NTFY="ntfy_url";
    // Hash only for one-time migration of the previous shared default topic.
    // Do not ship the old shared URL in the application binary.
    private static final String LEGACY_NTFY_SHA256=
            "2a757a24eedaa8a204429ebff77b63b19ac855ea1e7c20d5255ad63d58fb993e";
    private static final String KEY_NTFY_LAST="ntfy_last_status";
    static final String KEY_LAST="last_status";
    private static final String KEY_HISTORY="event_history_v1";
    static final String KEY_NEXT="next_alarm_ms";
    static final String KEY_NEXT_REASON="next_alarm_reason";
    static final String KEY_MODE="scheduler_mode";
    static final String KEY_SAMPLE_MINUTES="sample_interval_minutes";

    static final String MODE_OFF="off";
    static final String MODE_AUTO="auto_reset";
    static final String MODE_CUSTOM="custom";

    private static final String KEY_PLAN="quota_plan";
    private static final String KEY_ALLOWED="quota_allowed";
    private static final String KEY_LIMIT_REACHED="quota_limit_reached";
    private static final String KEY_PRIMARY_ACTIVE="quota_primary_active";
    private static final String KEY_PRIMARY_USED="quota_primary_used";
    private static final String KEY_PRIMARY_RESET="quota_primary_reset";
    private static final String KEY_SECONDARY_ACTIVE="quota_secondary_active";
    private static final String KEY_SECONDARY_USED="quota_secondary_used";
    private static final String KEY_SECONDARY_RESET="quota_secondary_reset";
    private static final String KEY_LAST_CHECK="quota_last_check";
    private static final String KEY_PRIMARY_CONFIRMED="quota_primary_confirmed";
    private static final String KEY_PRIMARY_CANDIDATE="quota_primary_candidate_reset_ms";
    private static final String KEY_PRIMARY_CANDIDATE_AT="quota_primary_candidate_first_ms";
    private static final String KEY_LAST_ALARM_RECEIVED="last_alarm_received";
    private static final String KEY_LAST_BACKUP_RECEIVED="last_backup_received";
    private static final String KEY_LAST_SAMPLING_ATTEMPT="last_sampling_attempt_ms";
    private static final java.util.concurrent.atomic.AtomicBoolean ALARM_RUNNING=
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final long DELIVERY_GRACE_MS=ScheduleDelivery.GRACE_MS;
    private static final String KEY_RESET_AVAILABLE="reset_available_count";
    private static final String KEY_RESET_CREDIT_ID="reset_credit_id";
    private static final String KEY_RESET_TITLE="reset_credit_title";
    private static final String KEY_RESET_DESCRIPTION="reset_credit_description";
    private static final String KEY_RESET_EXPIRES="reset_credit_expires";
    private static final String KEY_RESET_EXPIRIES="reset_credit_expiries";
    private static final String KEY_RESET_LAST_CHECK="reset_credit_last_check";
    private static final String KEY_RESET_ERROR="reset_credit_error";
    private static final String KEY_BANKED_ARMED="banked_reset_on_exhaustion";
    private static final String KEY_BANKED_ARMED_ID="banked_reset_armed_credit_id";
    private static final Object BANKED_RESET_LOCK=new Object();

    private static final String KEY_NEXT_KIND="next_event_kind";
    private static final String KEY_NEXT_AUTO_COUNT="next_event_auto_count";
    private static final String KEY_CHAIN_REMAINING="chain_remaining";
    private static final String KEY_CHAIN_RESET="chain_reset_ms";
    private static final String KEY_CHAIN_VERIFY_RESET="chain_verify_reset_ms";
    private static final String KEY_CHAIN_VERIFY_AT="chain_verify_at_ms";
    private static final String KEY_CHAIN_RETRY_AT="chain_retry_at_ms";
    private static final String KEY_AUTO_VERIFY="auto_verify_reset_ms";
    private static final String KEY_AUTO_VERIFY_AT="auto_verify_at_ms";
    private static final String KEY_AUTO_RETRY_AT="auto_retry_at_ms";
    // Persist the recovery alarm across process death, reboots and quota refreshes.
    private static final String KEY_MISSED_POLICY="missed_anchor_policy";
    private static final String KEY_SYNC_PLAN_REVISION="sync_plan_revision_v1";
    private static final String KEY_RECOVERY_AT="missed_anchor_recovery_at_ms";
    private static final String KEY_RECOVERY_ANCHOR="missed_anchor_recovery_anchor_ms";
    private static final String KEY_RECOVERY_COUNT="missed_anchor_recovery_count";
    private static final String KEY_VERIFY_RESET="missed_anchor_verify_reset_ms";
    private static final String POLICY_AT_RESET="at_reset";
    private static final String POLICY_NEXT_SLOT="next_slot";
    private static final String POLICY_SKIP="skip_today";
    private static final long FIVE_HOURS_MS=5*60*60_000L;

    private static final String EVENT_AUTO="auto";
    private static final String EVENT_ANCHOR="anchor";
    private static final String EVENT_CHAIN="chain";
    private static final String EVENT_ANCHOR_RETRY="anchor_retry";
    private static final String EVENT_RECOVERY="recovery";
    private static final String EVENT_RESUME="resume";
    private static final String KEY_RESUME_DONE_DAY="reset_first_done_day";
    private static final String KEY_RESUME_PENDING_DAY="reset_first_pending_day";
    private static final String KEY_RESUME_COUNT="reset_first_pending_count";
    private static final String KEY_RESUME_NEXT_AT="reset_first_next_at";
    private static final String KEY_RESUME_VERIFY="reset_first_verify_reset";

    private static final long RESET_TOLERANCE_MS=60_000L;
    private static final long RESET_GRACE_MS=15_000L;
    private static final int REQUEST_CODE=1001;
    private static final int BACKUP_JOB_ID=2101;
    private static final int ALARM_JOB_ID=2102;
    private static final int SAMPLE_JOB_ID=2201;
    private static final long BACKUP_DELAY_MS=90_000L;
    private static final long BACKUP_DEADLINE_EXTRA_MS=8*60_000L;

    static final class Snapshot {
        final String plan;
        final boolean allowed,limitReached;
        final boolean primaryActive;
        final boolean primaryConfirmed;
        final double primaryUsed;
        final long primaryResetMs;
        final boolean secondaryActive;
        final double secondaryUsed;
        final long secondaryResetMs;
        final long lastCheckMs;
        final int resetAvailableCount;
        final String resetCreditId,resetTitle,resetDescription,resetExpires,resetExpiries,resetError;

        Snapshot(SharedPreferences p){
            plan=p.getString(KEY_PLAN,"—");
            allowed=p.getBoolean(KEY_ALLOWED,true);
            limitReached=p.getBoolean(KEY_LIMIT_REACHED,false);
            primaryActive=p.getBoolean(KEY_PRIMARY_ACTIVE,false);
            primaryConfirmed=p.getBoolean(KEY_PRIMARY_CONFIRMED,false);
            primaryUsed=Double.longBitsToDouble(p.getLong(KEY_PRIMARY_USED,Double.doubleToLongBits(0)));
            primaryResetMs=p.getLong(KEY_PRIMARY_RESET,0);
            secondaryActive=p.getBoolean(KEY_SECONDARY_ACTIVE,false);
            secondaryUsed=Double.longBitsToDouble(p.getLong(KEY_SECONDARY_USED,Double.doubleToLongBits(0)));
            secondaryResetMs=p.getLong(KEY_SECONDARY_RESET,0);
            lastCheckMs=p.getLong(KEY_LAST_CHECK,0);
            resetAvailableCount=p.getInt(KEY_RESET_AVAILABLE,0);
            resetCreditId=p.getString(KEY_RESET_CREDIT_ID,"");
            resetTitle=p.getString(KEY_RESET_TITLE,"");
            resetDescription=p.getString(KEY_RESET_DESCRIPTION,"");
            resetExpires=p.getString(KEY_RESET_EXPIRES,"");
            resetExpiries=p.getString(KEY_RESET_EXPIRIES,"");
            resetError=p.getString(KEY_RESET_ERROR,"");
        }
    }

    static SharedPreferences prefs(Context c){return c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);}
    static Snapshot snapshot(Context c){return new Snapshot(prefs(c));}

    static String mode(Context c){
        SharedPreferences p=prefs(c);
        if(p.contains(KEY_MODE))return p.getString(KEY_MODE,MODE_OFF);
        return p.getBoolean("scheduler_enabled",false)?MODE_AUTO:MODE_OFF;
    }

    static void resetPlannedSchedule(Context c){clearChain(c);clearRecovery(c);clearDailyResume(c);clearAutoVerification(c);cancelAlarm(c);}

    static void setMode(Context c,String mode){
        prefs(c).edit().putString(KEY_MODE,mode).remove("scheduler_enabled").apply();
        if(!MODE_AUTO.equals(mode))clearAutoVerification(c);
        if(MODE_OFF.equals(mode)){clearChain(c);clearRecovery(c);clearDailyResume(c);cancelAlarm(c);}
        else reschedule(c);
    }

    static boolean enabled(Context c){return !MODE_OFF.equals(mode(c));}
    static int samplingMinutes(Context c){
        return Math.max(10,prefs(c).getInt(KEY_SAMPLE_MINUTES,10));
    }
    static void setSamplingMinutes(Context c,int minutes){
        prefs(c).edit().putInt(KEY_SAMPLE_MINUTES,Math.max(10,minutes)).apply();
        scheduleQuotaSampling(c);
    }
    static String last(Context c){
        return displayEvent(prefs(c).getString(KEY_LAST,""));
    }
    static String history(Context c){
        SharedPreferences p=prefs(c);
        String raw=p.getString(KEY_HISTORY,"");
        if(raw==null||raw.isEmpty()){
            String last=p.getString(KEY_LAST,"");
            return last==null||last.isEmpty()?"尚無紀錄":displayEvent(last);
        }
        String[] items=raw.split("\\u001e",-1);
        StringBuilder out=new StringBuilder();
        for(int i=items.length-1;i>=0;i--){
            String item=items[i].trim();
            if(item.isEmpty())continue;
            if(out.length()>0)out.append("\n");
            out.append(displayEvent(item));
        }
        return out.length()==0?"尚無紀錄":out.toString();
    }
    static void note(Context c,String message){
        SharedPreferences p=prefs(c);
        String encoded="@"+System.currentTimeMillis()+"|"+message;
        String oldHistory=p.getString(KEY_HISTORY,"");
        StringBuilder h=new StringBuilder();
        if(oldHistory!=null&&!oldHistory.isEmpty()){
            String[] items=oldHistory.split("\\u001e",-1);
            int start=Math.max(0,items.length-19);
            for(int i=start;i<items.length;i++){
                String item=items[i].trim();
                if(item.isEmpty())continue;
                if(h.length()>0)h.append("\u001e");
                h.append(item);
            }
        }else{
            String oldLast=p.getString(KEY_LAST,"");
            if(oldLast!=null&&!oldLast.isEmpty()&&!oldLast.equals("尚無紀錄")){
                h.append(oldLast);
            }
        }
        if(h.length()>0)h.append("\u001e");
        h.append(encoded);
        p.edit().putString(KEY_LAST,encoded).putString(KEY_HISTORY,h.toString()).apply();
    }
    private static String displayEvent(String item){
        if(item==null||item.isEmpty())return "尚無紀錄";
        if(item.startsWith("@")){
            int bar=item.indexOf('|');
            if(bar>1){
                try{
                    long ms=Long.parseLong(item.substring(1,bar));
                    return formatTime(ms)+" · "+item.substring(bar+1);
                }catch(Exception ignored){}
            }
        }
        return item;
    }
    static long next(Context c){return prefs(c).getLong(KEY_NEXT,0);}
    static String nextReason(Context c){return prefs(c).getString(KEY_NEXT_REASON,"");}
    static String ntfyUrl(Context c){
        migrateSharedNtfy(c);
        String value=prefs(c).getString(KEY_NTFY,"");
        return value==null?"":value.trim();
    }

    private static void migrateSharedNtfy(Context c){
        SharedPreferences p=prefs(c);
        String value=p.getString(KEY_NTFY,"");
        if(value==null||value.isEmpty())return;
        try{
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(
                    value.trim().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex=new StringBuilder();
            for(byte b:bytes)hex.append(String.format(Locale.ROOT,"%02x",b&0xff));
            if(LEGACY_NTFY_SHA256.equals(hex.toString())){
                p.edit().remove(KEY_NTFY).remove(KEY_NTFY_LAST).apply();
                note(c,"舊版共用 ntfy 網址已停用；需要時請自行建立新 topic");
            }
        }catch(Exception e){
            note(c,"ntfy 舊設定檢查失敗: "+safe(e));
        }
    }

    static String newNtfyUrl(){
        byte[] id=new byte[24];
        new SecureRandom().nextBytes(id);
        StringBuilder url=new StringBuilder("https://ntfy.sh/codex-");
        for(byte b:id)url.append(String.format(Locale.ROOT,"%02x",b&0xff));
        return url.toString();
    }

    static String ntfyLastStatus(Context c){
        if(ntfyUrl(c).isEmpty())return "未設定";
        return prefs(c).getString(KEY_NTFY_LAST,"尚未測試");
    }

    static void testNtfy(Context c){
        if(ntfyUrl(c).isEmpty()){
            prefs(c).edit().putString(KEY_NTFY_LAST,"未設定網址").apply();
            return;
        }
        sendNtfyOnly(c,"Codex Tools 測試","ntfy 通知測試成功");
    }
    static long lastSamplingAttempt(Context c){return prefs(c).getLong(KEY_LAST_SAMPLING_ATTEMPT,0);}
    private static boolean jobPending(Context c,int id){
        JobScheduler js=(JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        return js!=null&&js.getPendingJob(id)!=null;
    }
    static boolean samplingJobPending(Context c){return jobPending(c,SAMPLE_JOB_ID);}
    static boolean backupJobPending(Context c){return jobPending(c,BACKUP_JOB_ID)||jobPending(c,ALARM_JOB_ID);}
    static void ensureQuotaSampling(Context c){
        if(!samplingJobPending(c))scheduleQuotaSampling(c);
    }
    static String lastAlarmReceived(Context c){return prefs(c).getString(KEY_LAST_ALARM_RECEIVED,"—");}
    static String lastBackupReceived(Context c){return prefs(c).getString(KEY_LAST_BACKUP_RECEIVED,"—");}
    static void markAlarmReceived(Context c){
        prefs(c).edit().putString(KEY_LAST_ALARM_RECEIVED,formatTime(System.currentTimeMillis())).apply();
    }
    private static void markBackupReceived(Context c,String source){
        prefs(c).edit().putString(KEY_LAST_BACKUP_RECEIVED,
                formatTime(System.currentTimeMillis())+" · "+source).apply();
    }

    // Default policy: preserve remaining allowance until either window is exhausted.
    static boolean resetEligibleNow(Context c){
        Snapshot s=snapshot(c);
        return s.limitReached ||
                (s.primaryActive && s.primaryUsed>=99.999) ||
                (s.secondaryActive && s.secondaryUsed>=99.999);
    }

    static boolean isBankedResetArmed(Context c){
        return prefs(c).getBoolean(KEY_BANKED_ARMED,false);
    }

    static void armBankedReset(Context c,String creditId){
        synchronized(BANKED_RESET_LOCK){
            if(creditId==null || creditId.isEmpty())throw new IllegalArgumentException("沒有可用的 Banked Reset");
            if(!prefs(c).edit()
                    .putBoolean(KEY_BANKED_ARMED,true)
                    .putString(KEY_BANKED_ARMED_ID,creditId)
                    .commit())throw new IllegalStateException("無法儲存 Banked Reset 待命");
            note(c,"Banked Reset 已待命：5h 或週用量用盡後自動使用一次");
            scheduleQuotaSampling(c);
        }
    }

    static void cancelArmedBankedReset(Context c){
        synchronized(BANKED_RESET_LOCK){
            clearArmedBankedReset(c);
            note(c,"已取消 Banked Reset 自動待命");
        }
    }

    private static void clearArmedBankedReset(Context c){
        prefs(c).edit().remove(KEY_BANKED_ARMED).remove(KEY_BANKED_ARMED_ID).commit();
    }

    static boolean quotaExhausted(CodexClient.Quota q){
        return q.limitReached ||
                (q.primary!=null&&q.primary.usedPercent>=99.999) ||
                (q.secondary!=null&&q.secondary.usedPercent>=99.999);
    }

    static boolean resetEligible(CodexClient.Quota q){
        boolean coversFive=!q.plan.toLowerCase(Locale.ROOT).startsWith("pro");
        return (coversFive && q.primary!=null && q.primary.usedPercent>20. && q.primary.usedPercent<=100.) ||
                (q.secondary!=null && q.secondary.usedPercent>20. && q.secondary.usedPercent<=100.);
    }

    // Both foreground and background use the same native one-shot lock.
    static CodexClient.Quota observeForegroundQuota(Context c,CodexClient cli,CodexClient.Quota q) throws Exception{
        if(maybeConsumeArmedBankedReset(c,q))q=cli.getQuota();
        storeQuota(c,q,false);
        ensureQuotaSampling(c);
        reconcileAfterQuota(c,q);
        return q;
    }

    static boolean consumeResetCreditForUi(Context c,boolean partial,String creditId){
        if(creditId==null || creditId.isEmpty())return false;
        return consumeResetCreditInternal(c,partial,creditId,false);
    }

    // Sampling runs independently of the normal 5-hour automatic-trigger mode.
    // At most one saved reset is redeemed for each explicit opt-in.
    private static boolean maybeConsumeArmedBankedReset(Context c,CodexClient.Quota q){
        if(!isBankedResetArmed(c)||!quotaExhausted(q)||!resetEligible(q))return false;
        synchronized(BANKED_RESET_LOCK){
            if(!isBankedResetArmed(c))return false;
            String id=prefs(c).getString(KEY_BANKED_ARMED_ID,"");
            return consumeResetCreditInternal(c,false,id,true);
        }
    }

    static int chainRemaining(Context c){return prefs(c).getInt(KEY_CHAIN_REMAINING,0);}
    static long chainResetMs(Context c){return prefs(c).getLong(KEY_CHAIN_RESET,0);}

    static void checkNow(Context c){checkNow(c,true);}

    static void checkNow(Context c,boolean logEvent){
        try{
            CodexClient cli=new CodexClient(c);
            CodexClient.Quota q=cli.getQuota();
            storeQuota(c,q,false);
            refreshResetCredits(c,cli,logEvent);
            if(maybeConsumeArmedBankedReset(c,q))q=cli.getQuota();
            UsageHistory.refreshGlobalResetStats(c,false);
            if(logEvent)record(c,quotaHistorySummary(q));
            ensureQuotaSampling(c);
            reconcileAfterQuota(c,q);
            DeviceSync.afterSample(c);
        }catch(Exception e){
            if(logEvent)record(c,"更新用量失敗: "+safe(e));
        }
    }

    static void refreshResetCredits(Context c,CodexClient cli,boolean force){
        SharedPreferences p=prefs(c);
        long started=System.currentTimeMillis();
        if(!force&&started-p.getLong(KEY_RESET_LAST_CHECK,0)<10*60_000L)return;
        try{
            String account=new SecureStore(c).get("account_id");
            CodexClient.ResetCredits credits=cli.getResetCredits();
            if(account==null||!account.equals(new SecureStore(c).get("account_id")))return;
            boolean wasArmed=isBankedResetArmed(c);
            applyCreditState(c,CreditSyncState.official(credits,started));
            p.edit().putLong(KEY_RESET_LAST_CHECK,started).putString(KEY_RESET_ERROR,"").apply();
            BankedExpiryMonitor.check(c,credits);
            if(wasArmed&&!isBankedResetArmed(c)){
                record(c,"Banked Reset 已失效或到期，取消自動待命");
                notifyNtfy(c,"Codex Banked Reset 待命取消","預存重置已到期或不再可用");
            }
            UsageHistory.recordSnapshot(c,snapshot(c));
        }catch(Exception e){
            // A transport failure is not an official empty credit list.
            p.edit().putLong(KEY_RESET_LAST_CHECK,started).putString(KEY_RESET_ERROR,safe(e)).apply();
        }
    }

    static JSONObject applyCreditState(Context c,JSONObject incoming)throws Exception{
        // Keep this short lock independent of DeviceSync and BANKED_RESET_LOCK:
        // callers may be exchanging a snapshot while an official GET is running.
        synchronized(CreditSyncState.class){
            SharedPreferences p=prefs(c);
            String account=new SecureStore(c).get("account_id");
            if(account==null||account.isEmpty())return null;
            String owner=creditOwner(account);
            JSONObject old=syncCreditsRaw(c);
            JSONObject result=CreditSyncState.merge(old,incoming,System.currentTimeMillis());
            if(result==null)return null;
            if(old!=null&&old.toString().equals(result.toString())&&owner.equals(p.getString("sync_credits_owner","")))return result;
            JSONArray a=result.getJSONArray("available");
            JSONObject first=a.optJSONObject(0);
            SharedPreferences.Editor e=p.edit().putString("sync_credits_owner",owner).putString("sync_credits_json",result.toString())
                .putInt(KEY_RESET_AVAILABLE,result.optInt("count"));
            StringBuilder expiries=new StringBuilder();
            for(int i=0;i<a.length();i++){
                if(i>0)expiries.append("\n");
                expiries.append(i+1).append("|").append(a.getJSONObject(i).optString("expires_at"));
            }
            e.putString(KEY_RESET_EXPIRIES,expiries.toString());
            e.putString(KEY_RESET_CREDIT_ID,first==null?"":first.optString("id"))
                .putString(KEY_RESET_TITLE,first==null?"":first.optString("title"))
                .putString(KEY_RESET_DESCRIPTION,first==null?"":first.optString("description"))
                .putString(KEY_RESET_EXPIRES,first==null?"":first.optString("expires_at"));
            if(CreditSyncState.observed(result)>0&&isBankedResetArmed(c)){
                String id=p.getString(KEY_BANKED_ARMED_ID,"");
                boolean exists=false;
                for(int i=0;i<a.length();i++)if(id.equals(a.getJSONObject(i).optString("id")))exists=true;
                if(!exists)e.remove(KEY_BANKED_ARMED).remove(KEY_BANKED_ARMED_ID);
            }
            if(!e.commit())throw new IllegalStateException("同步 Banked Reset 儲存失敗");
            return result;
        }
    }
    static void clearCreditState(Context c){
        synchronized(CreditSyncState.class){
            prefs(c).edit().remove("sync_credits_json").remove("sync_credits_owner").remove(KEY_RESET_AVAILABLE).remove(KEY_RESET_CREDIT_ID)
                .remove(KEY_RESET_TITLE).remove(KEY_RESET_DESCRIPTION).remove(KEY_RESET_EXPIRES).remove(KEY_RESET_EXPIRIES)
                .remove(KEY_RESET_LAST_CHECK).remove(KEY_RESET_ERROR).remove(KEY_BANKED_ARMED).remove(KEY_BANKED_ARMED_ID).commit();
        }
    }

    static void consumeResetCredit(Context c){
        consumeResetCreditInternal(c,false,null,false);
    }

    static void consumeResetCreditNow(Context c){
        consumeResetCreditInternal(c,true,null,false);
    }

    private static boolean consumeResetCreditInternal(Context c,boolean allowPartial,
                                                       String requiredId,boolean automatic){
        synchronized(BANKED_RESET_LOCK){
            try{
                CodexClient cli=new CodexClient(c);
                String account=new SecureStore(c).get("account_id");
                // Always re-check server-side state immediately before spending a credit.
                CodexClient.Quota live=cli.getQuota();
                storeQuota(c,live,false);
                boolean exhausted=quotaExhausted(live);
                if(!resetEligible(live) || (!allowPartial&&!exhausted)){
                    record(c,!resetEligible(live)?"Reset 未執行：不符合官方重置條件":
                            "Reset 未執行：5 小時與週用量都尚未用盡");
                    refreshResetCredits(c,cli,true);
                    return false;
                }

                CodexClient.ResetCredits credits=cli.getResetCredits();
                CodexClient.ResetCredit credit=null;
                for(CodexClient.ResetCredit item:credits.available){
                    if(item.active() && (requiredId==null || requiredId.equals(item.id))){
                        credit=item;
                        break;
                    }
                }
                if(credit==null || credits.availableCount<=0){
                    refreshResetCredits(c,cli,true);
                    if(automatic){
                        clearArmedBankedReset(c);
                        record(c,"待命的 Banked Reset 已不可用，已取消待命");
                        notifyNtfy(c,"Codex Banked Reset 待命取消","原本選定的 Reset 已不可用或到期");
                    }else{
                        record(c,"目前沒有可用的 Banked Reset");
                    }
                    return false;
                }

                if(account==null||!account.equals(new SecureStore(c).get("account_id")))return false;
                CodexClient.ResetResult result=cli.consumeResetCredit(credit.id,!automatic,allowPartial);
                if(!account.equals(new SecureStore(c).get("account_id")))return result.windowsReset>0;
                if(result.windowsReset<=0){
                    refreshResetCredits(c,cli,true);
                    record(c,"Reset 未套用：伺服器沒有刷新任何用量視窗");
                    return false;
                }

                // Save the exact confirmed terminal ID before querying again; a
                // stale pending GET or a peer snapshot must not resurrect it.
                applyCreditState(c,CreditSyncState.used(syncCredits(c),credit,System.currentTimeMillis()));
                // A successful manual redemption also fulfills any armed request.
                clearArmedBankedReset(c);
                prefs(c).edit().putBoolean(KEY_PRIMARY_CONFIRMED,false).apply();
                String detail=(automatic?"Banked Reset 用盡後自動使用":"Banked Reset 手動使用")+
                        " · 重置 "+result.windowsReset+" 個視窗";
                record(c,detail);
                UsageHistory.addEvent(c,"banked_reset",detail,"Codex Credits");
                try{
                    Thread.sleep(1_000L);
                    CodexClient.Quota fresh=cli.getQuota();
                    storeQuota(c,fresh,false);
                    refreshResetCredits(c,cli,true);
                    if(MODE_AUTO.equals(mode(c)))scheduleAutoFromQuota(c,fresh);
                    else if(MODE_CUSTOM.equals(mode(c)))scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
                }catch(Exception e){record(c,"重置後更新用量失敗: "+safe(e));}
                DeviceSync.afterSample(c);
                notifyNtfy(c,automatic?"Codex Banked Reset 自動完成":"Codex Reset 完成",
                        "已重置 "+result.windowsReset+" 個 usage window");
                return true;
            }catch(Exception e){
                String error=(automatic?"自動 Banked Reset":"Banked Reset")+" 失敗: "+safe(e);
                record(c,error);
                UsageHistory.addEvent(c,"warning",error,"Codex Credits");
                // Keep armed mode for a later sampling retry on transient failures.
                return false;
            }
        }
    }

    static void manualTrigger(Context c){
        try{
            CodexClient cli=new CodexClient(c);
            cli.triggerMinimal(true);
            Thread.sleep(2_000L);
            CodexClient.Quota q=cli.getQuota();
            storeQuota(c,q,true);
            record(c,"手動觸發成功");
            notifyNtfy(c,"Codex 手動觸發成功",quotaNotification(q));
            if(MODE_AUTO.equals(mode(c)))scheduleAutoFromQuota(c,q);
            else if(MODE_CUSTOM.equals(mode(c)))scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
        }catch(Exception e){
            record(c,"手動觸發失敗: "+safe(e));
            notifyNtfy(c,"Codex 觸發失敗",safe(e));
        }
    }

    static boolean isCurrentDueEvent(Context c,long expectedWhen){
        return enabled(c)&&ScheduleDelivery.isDue(expectedWhen,next(c),System.currentTimeMillis());
    }
    static void onAlarm(Context c,long expectedWhen,String source){
        if(!isCurrentDueEvent(c,expectedWhen))return;
        synchronized(Scheduler.class){
            if(Math.abs(next(c)-expectedWhen)>2_000L||!ALARM_RUNNING.compareAndSet(false,true))return;
        }
        try{
            // A physical scheduled wake is retained on both devices. If desktop
            // is alive, give it one brief head start, then read official usage.
            // Cloudflare failure never blocks a locally eligible scheduled action.
            if(DeviceSync.enabled(c)){
                long oldPlan=prefs(c).getLong(KEY_SYNC_PLAN_REVISION,0);
                boolean lead=DeviceSync.beforeBackground(c);
                // A newly imported plan already owns a freshly recomputed
                // AlarmManager event. Never execute or defer the old event.
                if(!ScheduleDelivery.dueAfterPlanSync(enabled(c),oldPlan,
                        prefs(c).getLong(KEY_SYNC_PLAN_REVISION,0),expectedWhen,next(c),
                        System.currentTimeMillis()))return;
                long grace=prefs(c).getLong("sync_grace_alarm",0);
                if(ScheduleDelivery.desktopGrace(true,!lead,expectedWhen,grace)){
                    long retry=System.currentTimeMillis()+90_000L;
                    prefs(c).edit().putLong("sync_grace_alarm",retry).commit();
                    scheduleEvent(c,retry,"等候電腦先執行",
                        prefs(c).getString(KEY_NEXT_KIND,EVENT_AUTO),prefs(c).getInt(KEY_NEXT_AUTO_COUNT,0));
                    return;
                }
                prefs(c).edit().remove("sync_grace_alarm").apply();
            }
            UsageHistory.addEvent(c,"scheduler","已收到排程：原定 "+formatTime(expectedWhen),source);
            // A delayed anchor must respect the user's missed-anchor policy.
            if(handleLateAnchor(c,System.currentTimeMillis()))return;
            runScheduledEvent(c);
        }finally{ALARM_RUNNING.set(false);if(!DeviceSync.follower(c))DeviceSync.afterSample(c);}
    }

    private static void runScheduledEvent(Context c){
        String m=mode(c);
        if(MODE_OFF.equals(m)){cancelAlarm(c);return;}
        String kind=prefs(c).getString(KEY_NEXT_KIND,MODE_AUTO.equals(m)?EVENT_AUTO:EVENT_ANCHOR);
        if(MODE_AUTO.equals(m)||EVENT_AUTO.equals(kind)){
            runAutoCycle(c);
        }else if(EVENT_CHAIN.equals(kind)){
            runChain(c);
        }else if(EVENT_RECOVERY.equals(kind)){
            runRecovery(c);
        }else if(EVENT_RESUME.equals(kind)){
            runResume(c);
        }else{
            runAnchor(c,EVENT_ANCHOR_RETRY.equals(kind));
        }
    }

    private static void clearAutoVerification(Context c){
        prefs(c).edit().remove(KEY_AUTO_VERIFY).remove(KEY_AUTO_VERIFY_AT).remove(KEY_AUTO_RETRY_AT).apply();
    }

    private static void verifyAutoLater(Context c,long expected,long at){
        prefs(c).edit().putLong(KEY_AUTO_VERIFY,expected).putLong(KEY_AUTO_VERIFY_AT,at).remove(KEY_AUTO_RETRY_AT).apply();
        scheduleEvent(c,at,"確認 5h 視窗（只查詢用量）",EVENT_AUTO,0);
    }

    private static void runAutoCycle(Context c){
        try{
            CodexClient cli=new CodexClient(c);
            CodexClient.Quota q=cli.getQuota();
            storeQuota(c,q,false);

            Snapshot observed=snapshot(c);
            long now=System.currentTimeMillis(),pending=prefs(c).getLong(KEY_AUTO_VERIFY,0);
            if(pending>0){
                if(pendingConfirmed(pending,observed,now)){
                    clearAutoVerification(c);recordConfirmedWindow(c,observed.primaryResetMs);
                    record(c,"新 5h 視窗已確認");notifyNtfy(c,"Codex 5 小時用量已啟動",quotaNotification(q));
                    scheduleAutoFromQuota(c,q);return;
                }
                if(observed.primaryConfirmed&&observed.primaryResetMs>now){
                    clearAutoVerification(c);scheduleAutoFromQuota(c,q);return;
                }
                if(now<ScheduleDelivery.verifyDeadline(pending)){
                    long at=prefs(c).getLong(KEY_AUTO_VERIFY_AT,0);
                    verifyAutoLater(c,pending,at>now?at:ScheduleDelivery.nextVerify(pending,now));return;
                }
                clearAutoVerification(c);
                record(c,"自動接續確認逾時，重新判斷用量");
            }
            long retry=prefs(c).getLong(KEY_AUTO_RETRY_AT,0);
            if(retry>now&&!observed.primaryConfirmed){scheduleEvent(c,retry,"等候自動重試",EVENT_AUTO,0);return;}
            prefs(c).edit().remove(KEY_AUTO_RETRY_AT).apply();
            if(observed.primaryConfirmed && observed.primaryResetMs>System.currentTimeMillis()){
                record(c,"5 小時視窗已確認有效，等待重置");
                scheduleAutoFromQuota(c,q);
                return;
            }
            if(blocked(q)){
                record(c,"週用量已達限制，本次不觸發");
                notifyNtfy(c,"Codex 自動觸發略過","週用量目前不可用");
                scheduleAutoFromQuota(c,q);
                return;
            }

            long requestedAt=System.currentTimeMillis(),expected=requestedAt+FIVE_HOURS_MS;
            if(!prefs(c).edit().putLong(KEY_AUTO_VERIFY,expected)
                    .putLong(KEY_AUTO_VERIFY_AT,requestedAt+ScheduleDelivery.VERIFY_DELAY_MS).commit())
                throw new IllegalStateException("無法保存自動請求狀態");
            cli.triggerMinimal();
            Thread.sleep(2_000L);
            CodexClient.Quota after=cli.getQuota();
            if(newWindowConfirmed(q,after,requestedAt)){
                clearAutoVerification(c);
                storeQuota(c,after,true);
                record(c,"已確認自動建立新的 5 小時視窗");
                notifyNtfy(c,"Codex 5 小時用量已啟動",quotaNotification(after));
                scheduleAutoFromQuota(c,after);
            }else{
                storeQuota(c,after,false);
                record(c,"自動接續請求完成，但新視窗尚待官方確認");
                verifyAutoLater(c,expected,ScheduleDelivery.nextVerify(expected,System.currentTimeMillis()));
            }
        }catch(Exception e){
            record(c,"自動排程失敗: "+safe(e));
            notifyNtfy(c,"Codex 排程錯誤",safe(e));
            long pending=prefs(c).getLong(KEY_AUTO_VERIFY,0);
            if(pending>0&&System.currentTimeMillis()<ScheduleDelivery.verifyDeadline(pending))
                verifyAutoLater(c,pending,ScheduleDelivery.nextVerify(pending,System.currentTimeMillis()));
            else{
                clearAutoVerification(c);
                long at=System.currentTimeMillis()+15*60_000L;
                prefs(c).edit().putLong(KEY_AUTO_RETRY_AT,at).apply();
                scheduleEvent(c,at,"15 分鐘後重試",EVENT_AUTO,0);
            }
        }
    }

    private static void runAnchor(Context c,boolean retry){
        int autoCount=prefs(c).getInt(KEY_NEXT_AUTO_COUNT,0);
        // A process restart can redeliver the original anchor while a request
        // is already pending. Route it to the persisted GET-only recovery.
        if(prefs(c).getLong(KEY_VERIFY_RESET,0)>0){
            scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            return;
        }
        try{
            CodexClient cli=new CodexClient(c);
            CodexClient.Quota q=cli.getQuota();
            storeQuota(c,q,false);
            long now=System.currentTimeMillis();

            Snapshot observed=snapshot(c);
            if(observed.primaryConfirmed && observed.primaryResetMs>now){
                long reset=observed.primaryResetMs;
                long wait=reset-now;
                if(wait>=0 && wait<=RESET_TOLERANCE_MS){
                    record(c,"錨點距 5 小時重置僅 "+Math.max(1,wait/1000)+" 秒，延後至重置後再觸發");
                    scheduleEvent(c,reset+RESET_GRACE_MS,"等候 5 小時重置",EVENT_ANCHOR_RETRY,autoCount);
                    return;
                }
                long anchor=prefs(c).getLong(KEY_NEXT,now);
                planRecovery(c,anchor,autoCount,reset);
                if(prefs(c).getLong(KEY_RECOVERY_AT,0)>0)
                    record(c,"錨點時已有 5h 視窗，已安排今日補接續");
                else{
                    clearChain(c);
                    record(c,"錨點未啟動，依設定取消今日後續接續");
                }
                scheduleNextCustom(c,now+1_000L);
                return;
            }

            if(blocked(q)){
                record(c,"錨點到時但週用量不可用，本次略過");
                scheduleNextCustom(c,now+1_000L);
                return;
            }

            long requestedAt=System.currentTimeMillis(),expected=requestedAt+FIVE_HOURS_MS;
            long anchor=prefs(c).getLong(KEY_NEXT,requestedAt);
            if(!prefs(c).edit().putLong(KEY_RECOVERY_ANCHOR,anchor)
                    .putLong(KEY_RECOVERY_AT,requestedAt+ScheduleDelivery.VERIFY_DELAY_MS)
                    .putInt(KEY_RECOVERY_COUNT,autoCount).putLong(KEY_VERIFY_RESET,expected).commit())
                throw new IllegalStateException("無法保存錨點請求狀態");
            cli.triggerMinimal();
            Thread.sleep(2_000L);
            CodexClient.Quota after=cli.getQuota();
            if(!newWindowConfirmed(q,after,requestedAt)){
                storeQuota(c,after,false);
                record(c,"錨點請求已完成，稍後只查詢用量確認新 5h 視窗");
                prefs(c).edit().putLong(KEY_RECOVERY_AT,ScheduleDelivery.nextVerify(expected,System.currentTimeMillis())).apply();
                scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
                return;
            }
            clearRecovery(c);
            storeQuota(c,after,true);
            record(c,retry?"重置後延遲觸發成功":"錨點觸發成功");
            notifyNtfy(c,"Codex 排程觸發成功",quotaNotification(after));
            startChainFrom(c,after,autoCount);
            scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
        }catch(Exception e){
            record(c,"錨點觸發失敗: "+safe(e));
            notifyNtfy(c,"Codex 排程錯誤",safe(e));
            scheduleNextCustom(c,System.currentTimeMillis()+60_000L);
        }
    }

    private static boolean chainWouldBlockNextAnchor(Context c,long triggerAt){
        if(triggerAt<=0)return false;
        ScheduleConfig.Slot next=ScheduleConfig.nextAnchor(c,triggerAt+1_000L);
        if(next==null)return false;
        long predictedReset=triggerAt+5*60*60_000L;
        return next.whenMs < predictedReset-RESET_TOLERANCE_MS;
    }

    private static boolean stopChainIfWouldBlockAnchor(Context c,long triggerAt){
        if(!chainWouldBlockNextAnchor(c,triggerAt))return false;
        ScheduleConfig.Slot next=ScheduleConfig.nextAnchor(c,triggerAt+1_000L);
        clearChain(c);
        record(c,"自動接續停止：避免影響下一錨點 "+(next==null?"":formatTime(next.whenMs)));
        return true;
    }

    private static boolean pendingConfirmed(long expected,Snapshot observed,long now){
        return ScheduleDelivery.pendingConfirmed(expected,observed.primaryResetMs,observed.primaryConfirmed,now);
    }

    private static void clearChainVerification(Context c){
        prefs(c).edit().remove(KEY_CHAIN_VERIFY_RESET).remove(KEY_CHAIN_VERIFY_AT)
                .remove(KEY_CHAIN_RETRY_AT).apply();
    }

    private static void deferChain(Context c,long at,String reason){
        prefs(c).edit().putLong(KEY_CHAIN_RETRY_AT,at).apply();
        scheduleEvent(c,at,reason,EVENT_CHAIN,0);
    }

    private static void verifyChainLater(Context c,long expected,long at){
        // Persist both fields before scheduling, so app foreground refresh or
        // an Android job cannot turn a GET-only verification into another POST.
        prefs(c).edit().putLong(KEY_CHAIN_VERIFY_RESET,expected)
                .putLong(KEY_CHAIN_VERIFY_AT,at).remove(KEY_CHAIN_RETRY_AT).apply();
        scheduleEvent(c,at,"驗證接續是否成功（不重送請求）",EVENT_CHAIN,0);
    }

    private static void finishChainVerification(Context c,CodexClient.Quota q,Snapshot observed,int remaining){
        // Commit pending removal, count and next reset together before logs or
        // network notifications; process death cannot double-count a request.
        startChainFrom(c,q,Math.max(0,remaining-1));
        recordConfirmedWindow(c,observed.primaryResetMs);
        record(c,"已確認上一個 5h 自動接續"+(remaining>1?"，尚餘 "+(remaining-1)+" 次":""));
        scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
        notifyNtfy(c,"Codex 自動接續成功",quotaNotification(q));
    }

    private static void runChain(Context c){
        int remaining=chainRemaining(c);
        if(remaining<=0){
            clearChain(c);
            scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            return;
        }

        try{
            CodexClient cli=new CodexClient(c);
            CodexClient.Quota q=cli.getQuota();
            storeQuota(c,q,false);
            long now=System.currentTimeMillis();

            Snapshot observed=snapshot(c);
            // Retain a completed request as a pending verification for up to
            // 15 minutes; check quota only, never spend a second request.
            long expectedReset=prefs(c).getLong(KEY_CHAIN_VERIFY_RESET,0);
            if(expectedReset>0){
                if(pendingConfirmed(expectedReset,observed,now)){
                    finishChainVerification(c,q,observed,remaining);
                    return;
                }
                if(observed.primaryConfirmed&&observed.primaryResetMs>now){
                    clearChainVerification(c);
                    prefs(c).edit().putLong(KEY_CHAIN_RESET,observed.primaryResetMs).apply();
                    record(c,"已確認不同的有效 5h 視窗，未扣接續次數，等待重置");
                    scheduleNextCustom(c,now+1_000L);
                    return;
                }
                long verifyAt=prefs(c).getLong(KEY_CHAIN_VERIFY_AT,0);
                if(now<verifyAt){
                    verifyChainLater(c,expectedReset,verifyAt);
                    return;
                }
                if(now<ScheduleDelivery.verifyDeadline(expectedReset)){
                    record(c,"接續請求已發送，尚待確認；稍後只查詢用量");
                    verifyChainLater(c,expectedReset,ScheduleDelivery.nextVerify(expectedReset,now));
                    return;
                }
                clearChainVerification(c);
                record(c,"接續請求逾確認期限，保留接續次數，稍後重試");
                deferChain(c,now+RESET_GRACE_MS,"接續確認逾時，稍後重試");
                return;
            }
            long retryAt=prefs(c).getLong(KEY_CHAIN_RETRY_AT,0);
            if(retryAt>now){
                deferChain(c,retryAt,"接續等待重試時間");
                return;
            }
            prefs(c).edit().remove(KEY_CHAIN_RETRY_AT).apply();
            if(observed.primaryConfirmed && observed.primaryResetMs>now){
                long reset=observed.primaryResetMs;
                long triggerAt=Math.max(now+5_000L,reset+RESET_GRACE_MS);
                if(stopChainIfWouldBlockAnchor(c,triggerAt)){
                    scheduleNextCustom(c,now+1_000L);
                    return;
                }
                record(c,"自動接續等待實際 5 小時重置");
                prefs(c).edit().putLong(KEY_CHAIN_RESET,reset).apply();
                scheduleEvent(c,triggerAt,
                        "自動接續，尚餘 "+remaining+" 次",EVENT_CHAIN,0);
                return;
            }

            if(blocked(q)){
                record(c,"自動接續因週用量不可用而停止");
                clearChain(c);
                scheduleNextCustom(c,now+1_000L);
                return;
            }

            if(stopChainIfWouldBlockAnchor(c,now)){
                scheduleNextCustom(c,now+1_000L);
                return;
            }

            long requestedAt=System.currentTimeMillis(),expected=requestedAt+FIVE_HOURS_MS;
            // Write ahead of the network operation; a timeout/process restart
            // is ambiguous and must not be followed by an immediate POST.
            if(!prefs(c).edit().putLong(KEY_CHAIN_VERIFY_RESET,expected)
                    .putLong(KEY_CHAIN_VERIFY_AT,requestedAt+ScheduleDelivery.VERIFY_DELAY_MS).commit())
                throw new IllegalStateException("無法保存接續請求狀態");
            cli.triggerMinimal();
            Thread.sleep(2_000L);
            CodexClient.Quota after=cli.getQuota();
            if(!newWindowConfirmed(q,after,requestedAt)){
                storeQuota(c,after,false);
                Snapshot live=snapshot(c);
                if(pendingConfirmed(expected,live,System.currentTimeMillis())){
                    finishChainVerification(c,after,live,remaining);
                    return;
                }
                record(c,"接續請求已完成，稍後只查詢用量以確認新 5h 視窗");
                verifyChainLater(c,expected,ScheduleDelivery.nextVerify(expected,System.currentTimeMillis()));
                return;
            }
            storeQuota(c,after,true);
            startChainFrom(c,after,Math.max(0,remaining-1));
            record(c,"自動接續觸發成功"+(remaining>1?"，尚餘 "+(remaining-1)+" 次":""));
            scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            notifyNtfy(c,"Codex 自動接續成功",quotaNotification(after));
        }catch(Exception e){
            record(c,"自動接續失敗: "+safe(e));
            notifyNtfy(c,"Codex 自動接續錯誤",safe(e));
            long pending=prefs(c).getLong(KEY_CHAIN_VERIFY_RESET,0);
            if(pending>0&&System.currentTimeMillis()<ScheduleDelivery.verifyDeadline(pending))
                verifyChainLater(c,pending,ScheduleDelivery.nextVerify(pending,System.currentTimeMillis()));
            else{
                clearChainVerification(c);
                deferChain(c,System.currentTimeMillis()+5*60_000L,"自動接續 5 分鐘後重試");
            }
        }
    }

    private static void startChainFrom(Context c,CodexClient.Quota after,int count){
        Snapshot s=snapshot(c);
        if(count>0 && s.primaryConfirmed && s.primaryResetMs>System.currentTimeMillis()){
            long firstTrigger=s.primaryResetMs+RESET_GRACE_MS;
            if(chainWouldBlockNextAnchor(c,firstTrigger)){
                clearChain(c);
                ScheduleConfig.Slot next=ScheduleConfig.nextAnchor(c,firstTrigger+1_000L);
                record(c,"未啟動自動接續：會影響下一錨點 "+(next==null?"":formatTime(next.whenMs)));
                return;
            }
            if(!prefs(c).edit()
                    .remove(KEY_CHAIN_VERIFY_RESET).remove(KEY_CHAIN_VERIFY_AT).remove(KEY_CHAIN_RETRY_AT)
                    .putInt(KEY_CHAIN_REMAINING,count).putLong(KEY_CHAIN_RESET,s.primaryResetMs).commit())
                throw new IllegalStateException("無法儲存已確認接續狀態");
        }else{
            clearChain(c);
        }
    }

    private static void clearChain(Context c){
        prefs(c).edit().remove(KEY_CHAIN_REMAINING).remove(KEY_CHAIN_RESET)
                .remove(KEY_CHAIN_VERIFY_RESET).remove(KEY_CHAIN_VERIFY_AT).remove(KEY_CHAIN_RETRY_AT).commit();
    }

    /**
     * Reconcile OS jobs without replacing an already due alarm in a concurrent
     * sample or on app resume. Never post a trigger from this method.
     */
    static synchronized void repairBackgroundSchedule(Context c){
        if(ALARM_RUNNING.get())return;
        if(!enabled(c)){cancelAlarm(c);return;}
        long when=next(c),now=System.currentTimeMillis();
        if(when>0&&when<=now){
            if(MODE_CUSTOM.equals(mode(c))&&now-when>=24*3600_000L){
                clearChain(c);clearRecovery(c);clearDailyResume(c);
                record(c,"舊排程已逾一天，依當日規則重新安排");
                scheduleNextCustom(c,now+1_000L);return;
            }
            if(handleLateAnchor(c,now))return;
            armScheduledEvent(c,when);
            if(!backupJobPending(c))scheduleBackupJobs(c,when);
            return;
        }
        // Existing future alarm is still valid; after a permission grant or
        // reboot it needs to be re-installed without inventing a new anchor.
        if(when>0){
            armScheduledEvent(c,when);
            if(!backupJobPending(c))scheduleBackupJobs(c,when);
            return;
        }
        reschedule(c);
    }

    private static synchronized void reconcileAfterQuota(Context c,CodexClient.Quota q){
        if(ALARM_RUNNING.get())return;
        long when=next(c),now=System.currentTimeMillis();
        if(when>0&&when<=now+2_000L){repairBackgroundSchedule(c);return;}
        if(MODE_AUTO.equals(mode(c)))scheduleAutoFromQuota(c,q);
        else if(MODE_CUSTOM.equals(mode(c))){
            int remaining=chainRemaining(c);
            long expected=prefs(c).getLong(KEY_CHAIN_VERIFY_RESET,0);
            Snapshot observed=snapshot(c);
            if(remaining>0&&pendingConfirmed(expected,observed,now))
                finishChainVerification(c,q,observed,remaining);
            else scheduleNextCustom(c,now+1_000L);
        }
    }

    private static boolean handleLateAnchor(Context c,long now){
        long when=next(c);
        if(!MODE_CUSTOM.equals(mode(c))||when<=0||now-when<=DELIVERY_GRACE_MS||
                !EVENT_ANCHOR.equals(prefs(c).getString(KEY_NEXT_KIND,"")))return false;
        String policy=missedPolicy(c);
        int count=prefs(c).getInt(KEY_NEXT_AUTO_COUNT,0);
        if(POLICY_AT_RESET.equals(policy)&&now<when+FIVE_HOURS_MS)return false;
        // Retain the next nominal continuation, not a full extra chain later
        // in the day. This covers a screen-off device which missed 06:00.
        clearChain(c);
        clearRecovery(c);
        if(POLICY_NEXT_SLOT.equals(policy)){
            ScheduleConfig.Slot nextAnchor=ScheduleConfig.nextAnchor(c,when+1_000L);
            int slot=ScheduleDelivery.nextContinuationIndex(when,count,now,nextAnchor==null?0:nextAnchor.whenMs);
            if(slot>0){
                long nextSlot=when+slot*FIVE_HOURS_MS;
                prefs(c).edit().putLong(KEY_RECOVERY_ANCHOR,when)
                        .putLong(KEY_RECOVERY_AT,Math.max(now+1_000L,nextSlot))
                        .putInt(KEY_RECOVERY_COUNT,count-slot).remove(KEY_VERIFY_RESET).apply();
                record(c,"錨點延遲逾 15 分鐘，依設定安排下一個時段補接續");
                scheduleNextCustom(c,now+1_000L);
                return true;
            }
        }
        record(c,"錨點延遲逾 15 分鐘，依設定略過過期時段");
        scheduleNextCustom(c,now+1_000L);
        return true;
    }

    static void reschedule(Context c){
        String m=mode(c);
        if(MODE_OFF.equals(m)){cancelAlarm(c);return;}
        if(MODE_CUSTOM.equals(m)){
            scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            return;
        }

        Snapshot s=snapshot(c);
        long now=System.currentTimeMillis();
        long pending=prefs(c).getLong(KEY_AUTO_VERIFY,0);
        if(pending>0){
            long at=prefs(c).getLong(KEY_AUTO_VERIFY_AT,0);
            verifyAutoLater(c,pending,Math.max(now+1000L,at));return;
        }
        long retry=prefs(c).getLong(KEY_AUTO_RETRY_AT,0);
        if(retry>now&&!s.primaryConfirmed){scheduleEvent(c,retry,"等候自動重試",EVENT_AUTO,0);return;}
        if(s.primaryConfirmed && s.primaryResetMs>now){
            scheduleEvent(c,s.primaryResetMs+RESET_GRACE_MS,"5 小時視窗重置後",EVENT_AUTO,0);
        }else if(s.secondaryActive && s.secondaryUsed>=100.0 && s.secondaryResetMs>now){
            scheduleEvent(c,s.secondaryResetMs+RESET_GRACE_MS,"週用量重置後",EVENT_AUTO,0);
        }else{
            scheduleEvent(c,now+60_000L,"檢查並視需要觸發",EVENT_AUTO,0);
        }
    }

    private static void scheduleAutoFromQuota(Context c,CodexClient.Quota q){
        long now=System.currentTimeMillis();
        Snapshot s=snapshot(c);
        long pending=prefs(c).getLong(KEY_AUTO_VERIFY,0);
        if(pending>0){
            long at=prefs(c).getLong(KEY_AUTO_VERIFY_AT,0);
            verifyAutoLater(c,pending,Math.max(now+1000L,at));return;
        }
        long retry=prefs(c).getLong(KEY_AUTO_RETRY_AT,0);
        if(retry>now&&!s.primaryConfirmed){scheduleEvent(c,retry,"等候自動重試",EVENT_AUTO,0);return;}
        if(s.primaryConfirmed && s.primaryResetMs>now){
            scheduleEvent(c,s.primaryResetMs+RESET_GRACE_MS,"5 小時視窗重置後",EVENT_AUTO,0);
        }else if(q.secondary!=null&&q.secondary.usedPercent>=100.0&&q.secondary.resetAt>0){
            scheduleEvent(c,q.secondary.resetAt*1000L+RESET_GRACE_MS,"週用量重置後",EVENT_AUTO,0);
        }else{
            // No confirmed 5h window. A zero-usage primary_window may merely be a
            // sliding now+5h placeholder, so don't wait for that synthetic reset.
            scheduleEvent(c,now+15_000L,"尚未確認 5 小時視窗，準備觸發",EVENT_AUTO,0);
        }
    }

    static void clearRecovery(Context c){
        prefs(c).edit().remove(KEY_RECOVERY_AT).remove(KEY_RECOVERY_ANCHOR)
                .remove(KEY_RECOVERY_COUNT).remove(KEY_VERIFY_RESET).apply();
    }

    private static String missedPolicy(Context c){
        return prefs(c).getString(KEY_MISSED_POLICY,POLICY_NEXT_SLOT);
    }

    private static void planRecovery(Context c,long anchor,int autoCount,long reset){
        if(!MODE_CUSTOM.equals(mode(c))||reset<=0||anchor<=0)return;
        String policy=missedPolicy(c);
        if(POLICY_SKIP.equals(policy)||POLICY_NEXT_SLOT.equals(policy)&&autoCount<1)return;
        long at=POLICY_AT_RESET.equals(policy)?reset+RESET_GRACE_MS:
                Math.max(anchor+FIVE_HOURS_MS,reset+RESET_GRACE_MS);
        int remaining=POLICY_AT_RESET.equals(policy)?autoCount:Math.max(0,autoCount-1);
        ScheduleConfig.Slot next=ScheduleConfig.nextAnchor(c,anchor+1_000L);
        if(next!=null && at+FIVE_HOURS_MS>next.whenMs+RESET_TOLERANCE_MS){
            record(c,"錨點補接續會覆蓋下一個錨點，取消補接續");
            return;
        }
        prefs(c).edit().putLong(KEY_RECOVERY_ANCHOR,anchor)
                .putLong(KEY_RECOVERY_AT,at)
                .putInt(KEY_RECOVERY_COUNT,remaining).apply();
    }

    private static void detectMissedToday(Context c,long now){
        if(!MODE_CUSTOM.equals(mode(c))||POLICY_SKIP.equals(missedPolicy(c))
                ||prefs(c).getLong(KEY_RECOVERY_AT,0)>0)return;
        Snapshot q=snapshot(c);
        if(!q.primaryConfirmed||q.primaryResetMs<=now)return;
        LocalDate date=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate();
        for(ScheduleConfig.Rule rule:ScheduleConfig.rulesForDate(c,date)){
            if(!rule.enabled||rule.resume)continue;
            long anchor=date.atTime(rule.hour,rule.minute)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            if(now>=anchor && now<anchor+FIVE_HOURS_MS
                    && q.primaryResetMs-FIVE_HOURS_MS<anchor-2_000L){
                planRecovery(c,anchor,rule.autoCount,q.primaryResetMs);
                if(prefs(c).getLong(KEY_RECOVERY_AT,0)>0){
                    record(c,"偵測到今日錯過錨點，補接續排程已恢復");
                    break;
                }
            }
        }
    }

    private static boolean newWindowConfirmed(CodexClient.Quota before,CodexClient.Quota after,long requestedAt){
        if(after.primary==null)return false;
        long reset=after.primary.resetAt*1000L;
        long previous=before.primary==null?0:before.primary.resetAt*1000L;
        // Don't mistake a completed request in an already-running 5h window
        // for a new one, even if the remaining quota still rounds to 100%.
        // A 100% remaining quota after a POST may still be the server's idle
        // placeholder. Only actual consumption is instant evidence; zero-used
        // windows are confirmed by a stable follow-up observation.
        return after.primary.usedPercent>0.0001
                && (before.primary==null||before.primary.usedPercent<=0.0001||reset>previous+90_000L)
                && Math.abs(reset-requestedAt-FIVE_HOURS_MS)<=180_000L;
    }

    private static void runRecovery(Context c){
        long anchor=prefs(c).getLong(KEY_RECOVERY_ANCHOR,0);
        int autoCount=prefs(c).getInt(KEY_RECOVERY_COUNT,0);
        if(anchor<=0){scheduleNextCustom(c,System.currentTimeMillis()+1_000L);return;}
        try{
            CodexClient.Quota quota=new CodexClient(c).getQuota();
            storeQuota(c,quota,false);
            Snapshot live=snapshot(c);
            long now=System.currentTimeMillis();
            long verifyReset=prefs(c).getLong(KEY_VERIFY_RESET,0);
            if(verifyReset>0){
                // The first post-trigger quota may still look like an idle
                // now+5h placeholder. After >=2 minutes a fixed reset proves
                // this was actually started, without posting another request.
                if(pendingConfirmed(verifyReset,live,now)){
                    clearRecovery(c);
                    recordConfirmedWindow(c,live.primaryResetMs);
                    record(c,"新 5h 已由穩定重置時間確認，接續排程恢復");
                    notifyNtfy(c,"Codex 5h 啟動已確認",quotaNotification(quota));
                    startChainFrom(c,quota,autoCount);
                    scheduleNextCustom(c,now+1_000L);
                }else{
                    if(live.primaryConfirmed&&live.primaryResetMs>now){
                        prefs(c).edit().remove(KEY_VERIFY_RESET)
                                .putLong(KEY_RECOVERY_AT,live.primaryResetMs+RESET_GRACE_MS).apply();
                        record(c,"已確認不同有效視窗，補接續等待重置");
                    }else if(now<ScheduleDelivery.verifyDeadline(verifyReset)){
                        prefs(c).edit().putLong(KEY_RECOVERY_AT,ScheduleDelivery.nextVerify(verifyReset,now)).apply();
                        record(c,"新視窗尚待確認；只查詢用量");
                    }else if(POLICY_SKIP.equals(missedPolicy(c))){
                        clearRecovery(c);record(c,"伺服器未確認新視窗，依設定取消今日接續");
                    }else{
                        prefs(c).edit().remove(KEY_VERIFY_RESET).putLong(KEY_RECOVERY_AT,now+RESET_GRACE_MS).apply();
                        record(c,"確認逾時，稍後補接續");
                    }
                    scheduleNextCustom(c,now+1_000L);
                }
                return;
            }
            if(live.primaryConfirmed && live.primaryResetMs>now){
                // The next nominal slot cannot restart an active server window.
                long delayed=live.primaryResetMs+RESET_GRACE_MS;
                prefs(c).edit().putLong(KEY_RECOVERY_AT,delayed).apply();
                record(c,"補接續時仍有有效視窗，延到真正重置後");
                scheduleNextCustom(c,now+1_000L);
                return;
            }
            if(blocked(quota)){
                clearRecovery(c);
                record(c,"補接續因官方用量不可用而停止");
                scheduleNextCustom(c,now+1_000L);
                return;
            }
            CodexClient cli=new CodexClient(c);
            long requestedAt=System.currentTimeMillis(),expected=requestedAt+FIVE_HOURS_MS;
            if(!prefs(c).edit().putLong(KEY_VERIFY_RESET,expected).putLong(KEY_RECOVERY_AT,requestedAt+ScheduleDelivery.VERIFY_DELAY_MS).commit())
                throw new IllegalStateException("無法保存補接續請求狀態");
            cli.triggerMinimal();
            Thread.sleep(2_000L);
            CodexClient.Quota after=cli.getQuota();
            if(newWindowConfirmed(quota,after,requestedAt)){
                clearRecovery(c);
                storeQuota(c,after,true);
                record(c,"錨點失敗後已完成今日補接續");
                notifyNtfy(c,"Codex 今日補接續成功",quotaNotification(after));
                startChainFrom(c,after,autoCount);
                scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            }else{
                storeQuota(c,after,false);
                prefs(c).edit().putLong(KEY_RECOVERY_AT,ScheduleDelivery.nextVerify(expected,System.currentTimeMillis())).apply();
                record(c,"補接續請求已完成，稍後只查詢用量驗證新視窗");
                scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            }
        }catch(Exception e){
            record(c,"補接續失敗: "+safe(e));
            prefs(c).edit().putLong(KEY_RECOVERY_AT,System.currentTimeMillis()+15*60_000L).apply();
            scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
        }
    }

    static long projectedBusyUntilMs(Context c){
        Snapshot q=snapshot(c);
        long now=System.currentTimeMillis();
        long active=q.primaryConfirmed&&q.primaryResetMs>now?q.primaryResetMs:0;
        int remaining=chainRemaining(c);
        long base=Math.max(chainResetMs(c),active);
        if(remaining>0&&base>0)active=Math.max(active,base+remaining*FIVE_HOURS_MS);
        long pendingVerify=prefs(c).getLong(KEY_CHAIN_VERIFY_RESET,0);
        if(pendingVerify>now)active=Math.max(active,pendingVerify+Math.max(0,remaining-1)*FIVE_HOURS_MS);
        return active;
    }

    static final class DayResume {
        final long whenMs;
        final int autoCount;
        final String date;
        DayResume(long at,int count,String date){this.whenMs=at;this.autoCount=count;this.date=date;}
    }

    static void clearDailyResume(Context c){
        prefs(c).edit().remove(KEY_RESUME_DONE_DAY).remove(KEY_RESUME_PENDING_DAY)
                .remove(KEY_RESUME_COUNT).remove(KEY_RESUME_NEXT_AT).remove(KEY_RESUME_VERIFY).apply();
    }

    private static void clearResumePending(Context c){
        prefs(c).edit().remove(KEY_RESUME_PENDING_DAY).remove(KEY_RESUME_COUNT)
                .remove(KEY_RESUME_NEXT_AT).remove(KEY_RESUME_VERIFY).apply();
    }

    private static DayResume nextDayResume(Context c,long afterMs){
        SharedPreferences p=prefs(c);
        ZoneId zone=ZoneId.systemDefault();
        long now=System.currentTimeMillis();
        LocalDate today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        String done=p.getString(KEY_RESUME_DONE_DAY,"");
        String pending=p.getString(KEY_RESUME_PENDING_DAY,"");
        // Retain a pending post-request verification or retry across sampling,
        // process death and Android reboot.
        long pendingAt=p.getLong(KEY_RESUME_NEXT_AT,0);
        if(!pending.isEmpty() && pendingAt>0 && !pending.equals(done)){
            try{
                LocalDate date=LocalDate.parse(pending);
                if(!date.isBefore(today) && !date.isAfter(today.plusDays(1)))
                    return new DayResume(Math.max(now+1_000L,pendingAt),
                        p.getInt(KEY_RESUME_COUNT,0),pending);
            }catch(Exception ignored){}
            clearResumePending(c);
        }
        Snapshot q=snapshot(c);
        for(int offset=0;offset<=7;offset++){
            LocalDate date=today.plusDays(offset);
            if(!done.isEmpty()&&date.toString().compareTo(done)<=0)continue;
            int configured=ScheduleConfig.resumeForDate(c,date);
            if(configured<0)continue;
            long start=date.atStartOfDay(zone).toInstant().toEpochMilli();
            long end=date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
            long reset=q.primaryConfirmed&&q.primaryResetMs>now?q.primaryResetMs:0;
            // An already-started chain can run into tomorrow. Do not let a
            // tomorrow override start over those committed continuation windows.
            long reserved=reset;
            long chainBase=chainResetMs(c);
            int chainCount=chainRemaining(c);
            if(chainCount>0 && chainBase>0){
                reserved=Math.max(reserved,Math.max(reset,chainBase)+chainCount*FIVE_HOURS_MS);
            }
            long at=Math.max(Math.max(afterMs,now),Math.max(start,reserved))+RESET_GRACE_MS;
            if(at>=end)continue;
            ScheduleConfig.Slot anchor=ScheduleConfig.nextAnchor(c,at-1_000L);
            long nextFixed=anchor==null?Long.MAX_VALUE:anchor.whenMs;
            if(nextFixed!=Long.MAX_VALUE && at+FIVE_HOURS_MS>nextFixed+RESET_TOLERANCE_MS)continue;
            // Weekly continuation covers the whole day, with the final 5h
            // window allowed to cross midnight. Tomorrow resumes at its reset.
            boolean continuous=ScheduleConfig.continuousForDate(c,date);
            long latest=continuous?end-1:at+6*FIVE_HOURS_MS;
            if(nextFixed!=Long.MAX_VALUE)latest=Math.min(latest,nextFixed-FIVE_HOURS_MS);
            int possible=(int)Math.max(0,Math.min(6,(latest-at)/FIVE_HOURS_MS));
            return new DayResume(at,Math.min(configured,possible),date.toString());
        }
        return null;
    }

    private static void delayResume(Context c,String date,int count,long at,long verify){
        SharedPreferences.Editor e=prefs(c).edit()
                .putString(KEY_RESUME_PENDING_DAY,date)
                .putInt(KEY_RESUME_COUNT,count)
                .putLong(KEY_RESUME_NEXT_AT,Math.max(at,System.currentTimeMillis()+1_000L));
        if(verify>0)e.putLong(KEY_RESUME_VERIFY,verify);
        else e.remove(KEY_RESUME_VERIFY);
        e.apply();
        scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
    }

    private static void runResume(Context c){
        SharedPreferences p=prefs(c);
        String date=p.getString(KEY_RESUME_PENDING_DAY,"");
        int count=p.getInt(KEY_RESUME_COUNT,0);
        if(date.isEmpty()){scheduleNextCustom(c,System.currentTimeMillis()+1_000L);return;}
        LocalDate day;
        try{day=LocalDate.parse(date);}catch(Exception e){clearResumePending(c);reschedule(c);return;}
        if(!day.equals(LocalDate.now())){
            clearResumePending(c);
            scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            return;
        }
        try{
            CodexClient cli=new CodexClient(c);
            CodexClient.Quota before=cli.getQuota();
            storeQuota(c,before,false);
            Snapshot live=snapshot(c);
            long now=System.currentTimeMillis();
            long verifying=p.getLong(KEY_RESUME_VERIFY,0);
            if(verifying>0){
                if(pendingConfirmed(verifying,live,now)){
                    prefs(c).edit().putString(KEY_RESUME_DONE_DAY,date).apply();
                    clearResumePending(c);
                    recordConfirmedWindow(c,live.primaryResetMs);
                    record(c,"已確認首次 5h 接續，啟動後續排程");
                    startChainFrom(c,before,count);
                    scheduleNextCustom(c,now+1_000L);
                }else{
                    if(live.primaryConfirmed&&live.primaryResetMs>now)
                        delayResume(c,date,count,live.primaryResetMs+RESET_GRACE_MS,0);
                    else if(now<ScheduleDelivery.verifyDeadline(verifying))
                        delayResume(c,date,count,ScheduleDelivery.nextVerify(verifying,now),verifying);
                    else delayResume(c,date,count,now+RESET_GRACE_MS,0);
                    record(c,"首次接續尚待伺服器確認，依確認期限再檢查");
                }
                return;
            }
            if(live.primaryConfirmed&&live.primaryResetMs>now){
                record(c,"接續等待目前有效 5h 視窗真正結束");
                delayResume(c,date,count,live.primaryResetMs+RESET_GRACE_MS,0);
                return;
            }
            if(blocked(before)){
                record(c,"首次接續因週用量限制，15 分鐘後確認");
                delayResume(c,date,count,now+15*60_000L,0);
                return;
            }
            long requestedAt=System.currentTimeMillis(),expected=requestedAt+FIVE_HOURS_MS;
            if(!p.edit().putLong(KEY_RESUME_VERIFY,expected).putLong(KEY_RESUME_NEXT_AT,requestedAt+ScheduleDelivery.VERIFY_DELAY_MS).commit())
                throw new IllegalStateException("無法保存首次接續請求狀態");
            cli.triggerMinimal();
            Thread.sleep(2_000L);
            CodexClient.Quota after=cli.getQuota();
            if(newWindowConfirmed(before,after,requestedAt)){
                storeQuota(c,after,true);
                prefs(c).edit().putString(KEY_RESUME_DONE_DAY,date).apply();
                clearResumePending(c);
                record(c,"首次 5h 接續成功");
                notifyNtfy(c,"Codex 5h 已依重置接續",quotaNotification(after));
                startChainFrom(c,after,count);
                scheduleNextCustom(c,System.currentTimeMillis()+1_000L);
            }else{
                storeQuota(c,after,false);
                record(c,"首次接續請求完成，稍後只查詢用量確認新視窗");
                delayResume(c,date,count,ScheduleDelivery.nextVerify(expected,System.currentTimeMillis()),expected);
            }
        }catch(Exception e){
            record(c,"首次 5h 接續失敗："+safe(e));
            long expected=p.getLong(KEY_RESUME_VERIFY,0),now=System.currentTimeMillis();
            if(expected>0&&now<ScheduleDelivery.verifyDeadline(expected))
                delayResume(c,date,count,ScheduleDelivery.nextVerify(expected,now),expected);
            else delayResume(c,date,count,now+15*60_000L,0);
        }
    }

    static void scheduleNextCustom(Context c,long afterMs){
        detectMissedToday(c,System.currentTimeMillis());
        ScheduleConfig.Slot anchor=ScheduleConfig.nextAnchor(c,afterMs);
        DayResume resume=nextDayResume(c,afterMs);
        long resumeMs=resume==null?Long.MAX_VALUE:resume.whenMs;
        long anchorMs=anchor==null?Long.MAX_VALUE:anchor.whenMs;

        int remaining=chainRemaining(c);
        long reset=chainResetMs(c);
        long verifying=prefs(c).getLong(KEY_CHAIN_VERIFY_AT,0),retryAt=prefs(c).getLong(KEY_CHAIN_RETRY_AT,0);
        Snapshot observed=snapshot(c);
        long active=observed.primaryConfirmed&&observed.primaryResetMs>System.currentTimeMillis()?observed.primaryResetMs:0;
        long chainMs=remaining>0?ScheduleDelivery.nextChain(afterMs,reset,active,verifying,retryAt,RESET_GRACE_MS):Long.MAX_VALUE;
        // A confirmation GET cannot block a new 5h window; only POSTs need
        // the next-anchor collision test.
        if(verifying<=0&&chainMs!=Long.MAX_VALUE && chainWouldBlockNextAnchor(c,chainMs)){
            clearChain(c);
            remaining=0;
            chainMs=Long.MAX_VALUE;
        }
        long recoveryMs=prefs(c).getLong(KEY_RECOVERY_AT,0);
        int recoveryCount=prefs(c).getInt(KEY_RECOVERY_COUNT,0);
        if(recoveryMs<=0)recoveryMs=Long.MAX_VALUE;
        else recoveryMs=Math.max(afterMs+1_000L,recoveryMs);

        if(recoveryMs==Long.MAX_VALUE && chainMs==Long.MAX_VALUE && anchorMs==Long.MAX_VALUE && resumeMs==Long.MAX_VALUE){
            cancelAlarm(c);
            prefs(c).edit().putString(KEY_NEXT_REASON,"尚未設定可用時段").apply();
            return;
        }

        if(recoveryMs<=anchorMs && recoveryMs<=chainMs && recoveryMs<=resumeMs){
            String reason=prefs(c).getLong(KEY_VERIFY_RESET,0)>0
                    ?"確認已發送的 Codex 請求是否啟動 5h":
                    "錯過錨點 · 今日補接續，後續自動 "+recoveryCount+" 次";
            scheduleEvent(c,recoveryMs,reason,EVENT_RECOVERY,recoveryCount);
        }else if(chainMs<=anchorMs && chainMs<=resumeMs){
            scheduleEvent(c,chainMs,verifying>0?"驗證接續是否成功（不重送請求）":retryAt>0&&chainMs==retryAt?"接續等待重試時間":"自動接續，尚餘 "+remaining+" 次",EVENT_CHAIN,0);
         }else if(resumeMs<=anchorMs){
            SharedPreferences.Editor e=prefs(c).edit()
                    .putString(KEY_RESUME_PENDING_DAY,resume.date)
                    .putInt(KEY_RESUME_COUNT,resume.autoCount)
                    .putLong(KEY_RESUME_NEXT_AT,resume.whenMs);
            e.apply();
            scheduleEvent(c,resume.whenMs,"5h 重置後接續，後續自動 "+resume.autoCount+" 次",
                    EVENT_RESUME,resume.autoCount);
        }else{
            scheduleEvent(c,anchor.whenMs,
                    anchor.source+"錨點"+(anchor.autoCount>0?"，後續自動 "+anchor.autoCount+" 次":""),
                    EVENT_ANCHOR,anchor.autoCount);
        }
    }

    private static ScheduleConfig.Slot nextEligibleAnchor(Context c,long afterMs){
        // Do not pre-filter a 06:00 anchor merely because a server window
        // started seconds earlier: onAlarm must apply the chosen recovery policy.
        return ScheduleConfig.nextAnchor(c,afterMs);
    }

    static boolean canExact(Context c){
        AlarmManager am=(AlarmManager)c.getSystemService(Context.ALARM_SERVICE);
        return Build.VERSION.SDK_INT<31||am.canScheduleExactAlarms();
    }

    static Intent exactSettings(Context c){
        return new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,Uri.parse("package:"+c.getPackageName()));
    }

    private static synchronized void scheduleEvent(Context c,long when,String reason,String kind,int autoCount){
        prefs(c).edit().putLong(KEY_NEXT,when).putString(KEY_NEXT_REASON,reason)
                .putString(KEY_NEXT_KIND,kind).putInt(KEY_NEXT_AUTO_COUNT,autoCount).apply();
        armScheduledEvent(c,when);
        scheduleBackupJobs(c,when);
    }

    private static void armScheduledEvent(Context c,long when){
        AlarmManager am=(AlarmManager)c.getSystemService(Context.ALARM_SERVICE);
        if(am==null)return;
        PendingIntent pi=pendingIntent(c,when);
        long at=Math.max(System.currentTimeMillis()+1_000L,when);
        try{
            if(canExact(c)){am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pi);return;}
        }catch(SecurityException ignored){/* permission may change while scheduling */}
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pi);
    }

    static void cancelAlarm(Context c){
        AlarmManager am=(AlarmManager)c.getSystemService(Context.ALARM_SERVICE);
        if(am!=null)am.cancel(pendingIntent(c,0));
        JobScheduler js=(JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if(js!=null){
            js.cancel(BACKUP_JOB_ID);
            js.cancel(ALARM_JOB_ID);
        }
        prefs(c).edit()
                .remove(KEY_NEXT)
                .remove(KEY_NEXT_REASON)
                .remove(KEY_NEXT_KIND)
                .remove(KEY_NEXT_AUTO_COUNT)
                .apply();
    }

    private static void scheduleBackupJobs(Context c,long when){
        JobScheduler js=(JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if(js==null)return;

        long now=System.currentTimeMillis();
        long delay=Math.max(0,when-now+BACKUP_DELAY_MS);

        PersistableBundle extras=new PersistableBundle();
        extras.putLong("expected_when",when);
        extras.putString("source","單次保底");
        JobInfo backup=new JobInfo.Builder(BACKUP_JOB_ID,
                new ComponentName(c,BackupJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(delay)
                .setOverrideDeadline(delay+BACKUP_DEADLINE_EXTRA_MS)
                .setPersisted(true)
                .setExtras(extras)
                .build();
        if(js.schedule(backup)!=JobScheduler.RESULT_SUCCESS)record(c,"保底 Job 未能排入 Android 排程");
    }

    static void enqueueImmediateAlarmJob(Context c,long when){
        if(!isCurrentDueEvent(c,when))return;
        JobScheduler js=(JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if(js==null)return;
        PersistableBundle extras=new PersistableBundle();
        extras.putLong("expected_when",when);
        extras.putString("source","鬧鐘轉交 Job");
        JobInfo.Builder job=new JobInfo.Builder(ALARM_JOB_ID,new ComponentName(c,BackupJobService.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setExtras(extras);
        if(Build.VERSION.SDK_INT>=31)job.setExpedited(true);
        if(js.schedule(job.build())!=JobScheduler.RESULT_SUCCESS){
            JobInfo fallback=new JobInfo.Builder(ALARM_JOB_ID,new ComponentName(c,BackupJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(0)
                .setExtras(extras).build();
            if(js.schedule(fallback)!=JobScheduler.RESULT_SUCCESS)record(c,"立即 Job 未能排入，等待原保底排程");
        }
    }

    static void onBackupJob(Context c,long expectedWhen,String source){
        if(!enabled(c)||expectedWhen<=0)return;
        long now=System.currentTimeMillis();
        long current=next(c);

        if(current<=0 || Math.abs(current-expectedWhen)>2_000L || now+2_000L<expectedWhen){
            return; // stale backup for an event that has already been rescheduled.
        }

        markBackupReceived(c,source);
        note(c,"保底排程接管 · "+source);
        onAlarm(c,expectedWhen,source);
    }

    private static PendingIntent pendingIntent(Context c,long when){
        return PendingIntent.getBroadcast(c,REQUEST_CODE,new Intent(c,AlarmReceiver.class).putExtra("expected_when",when),
                PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
    }

    static String formatTime(long ms){
        if(ms<=0)return "—";
        ZonedDateTime z=Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault());
        LocalDate d=z.toLocalDate();
        LocalDate today=LocalDate.now(ZoneId.systemDefault());
        String time=String.format(Locale.TAIWAN,"%02d:%02d:%02d",z.getHour(),z.getMinute(),z.getSecond());
        if(d.equals(today))return time;
        if(d.equals(today.plusDays(1)))return "明天 "+time;
        if(d.equals(today.minusDays(1)))return "昨天 "+time;
        String[] weekday={"一","二","三","四","五","六","日"};
        return String.format(Locale.TAIWAN,"%d/%d (%s) %s",
                d.getMonthValue(),d.getDayOfMonth(),weekday[d.getDayOfWeek().getValue()-1],time);
    }

    static String formattedNext(Context c){
        long t=next(c);
        if(t<=0)return "尚未排程";
        String reason=nextReason(c);
        return formatTime(t)+(reason.isEmpty()?"":" · "+reason);
    }

    static String customPreview(Context c){
        StringBuilder b=new StringBuilder();
        if(chainRemaining(c)>0 && chainResetMs(c)>0){
            long t=chainResetMs(c)+RESET_GRACE_MS;
            b.append("接續 ").append(chainRemaining(c)).append(" 次：")
                    .append(formatTime(t));
            long estimated=t;
            for(int i=1;i<Math.min(chainRemaining(c),3);i++){
                estimated+=5*60*60_000L;
                b.append(" → ").append(formatTime(estimated));
            }
        }
        ScheduleConfig.Slot a=ScheduleConfig.nextAnchor(c,System.currentTimeMillis()+1_000L);
        if(a!=null){
            if(b.length()>0)b.append("\n");
            b.append("下一錨點：").append(formatTime(a.whenMs));
            if(a.autoCount>0)b.append(" + 自動 ").append(a.autoCount).append(" 次");
        }
        return b.length()==0?"尚無排程":b.toString();
    }

    private static boolean blocked(CodexClient.Quota q){
        return !q.allowed || (q.secondary!=null&&q.secondary.usedPercent>=100.0);
    }

    static synchronized void storeQuota(Context c,CodexClient.Quota q,boolean confirmBecauseTriggered){
        SharedPreferences p=prefs(c);
        long now=System.currentTimeMillis();
        long previousCheck=p.getLong(KEY_LAST_CHECK,0);
        long previousReset=p.getLong(KEY_PRIMARY_RESET,0);
        boolean previousConfirmed=p.getBoolean(KEY_PRIMARY_CONFIRMED,false);
        double previousWeeklyUsed=Double.longBitsToDouble(
                p.getLong(KEY_SECONDARY_USED,Double.doubleToLongBits(0)));
        long previousWeeklyReset=p.getLong(KEY_SECONDARY_RESET,0);
        boolean naturalWeekly=previousWeeklyReset>0 &&
                now>=previousWeeklyReset-15*60_000L &&
                now<=previousWeeklyReset+60*60_000L;
        boolean unexpectedWeeklyRefresh=q.secondary!=null &&
                previousWeeklyUsed-q.secondary.usedPercent>2.0 && !naturalWeekly;

        boolean confirmed=false;
        long newReset=0,candidate=0,candidateAt=0;
        if(q.primary!=null){
            newReset=q.primary.resetAt*1000L;
            candidate=p.getLong(KEY_PRIMARY_CANDIDATE,previousReset);
            candidateAt=p.getLong(KEY_PRIMARY_CANDIDATE_AT,previousCheck);
            // Track a candidate across intervening foreground/background polls.
            // A rolling idle reset must not become confirmed simply from a POST.
            if(!ScheduleDelivery.sameCandidate(candidate,newReset)||candidateAt<=0||candidateAt>now
                    ||now-candidateAt>6*3600_000L){
                candidate=newReset;candidateAt=now;
            }
            confirmed=confirmBecauseTriggered||q.primary.usedPercent>0.0001
                    ||(previousConfirmed&&previousReset>now&&Math.abs(newReset-previousReset)<=120_000L)
                    ||ScheduleDelivery.stableObservation(candidateAt,candidate,now,newReset);
        }

        // A global reset can replace a confirmed 5h window with a zero-usage
        // sliding placeholder having nearly the same timestamp. Do not preserve
        // the old confirmed window or its 5h forecast line across that event.
        if(unexpectedWeeklyRefresh && q.primary!=null &&
                q.primary.usedPercent<=0.0001){
            confirmed=false;candidate=newReset;candidateAt=now;
        }

        SharedPreferences.Editor e=p.edit()
                .putLong(KEY_PRIMARY_CANDIDATE,candidate).putLong(KEY_PRIMARY_CANDIDATE_AT,candidateAt)
                .putString(KEY_PLAN,q.plan)
                .putBoolean(KEY_ALLOWED,q.allowed)
                .putBoolean(KEY_LIMIT_REACHED,q.limitReached)
                .putLong(KEY_LAST_CHECK,now)
                .putBoolean(KEY_PRIMARY_CONFIRMED,confirmed);

        if(q.primary!=null){
            e.putBoolean(KEY_PRIMARY_ACTIVE,true)
                    .putLong(KEY_PRIMARY_USED,Double.doubleToLongBits(q.primary.usedPercent))
                    .putLong(KEY_PRIMARY_RESET,newReset);
        }else{
            e.putBoolean(KEY_PRIMARY_ACTIVE,false)
                    .putBoolean(KEY_PRIMARY_CONFIRMED,false)
                    .putLong(KEY_PRIMARY_USED,Double.doubleToLongBits(0))
                    .putLong(KEY_PRIMARY_RESET,0);
        }

        if(q.secondary!=null){
            e.putBoolean(KEY_SECONDARY_ACTIVE,true)
                    .putLong(KEY_SECONDARY_USED,Double.doubleToLongBits(q.secondary.usedPercent))
                    .putLong(KEY_SECONDARY_RESET,q.secondary.resetAt*1000L);
        }else{
            e.putBoolean(KEY_SECONDARY_ACTIVE,false)
                    .putLong(KEY_SECONDARY_USED,Double.doubleToLongBits(0))
                    .putLong(KEY_SECONDARY_RESET,0);
        }
        e.apply();
        UsageHistory.recordSnapshot(c,snapshot(c));
        if(confirmBecauseTriggered && confirmed){
            recordConfirmedWindow(c,newReset);
        }
    }

    private static Object seconds(SharedPreferences p,String key){
        long v=p.getLong(key,0);return v>0?v/1000:JSONObject.NULL;
    }
    private static Object nullable(String s){return s==null||s.isEmpty()?JSONObject.NULL:s;}
    private static JSONArray portableRules(java.util.List<ScheduleConfig.Rule> rules)throws Exception{
        JSONArray a=new JSONArray();
        for(ScheduleConfig.Rule r:rules){
            JSONArray days=new JSONArray();for(boolean day:r.days)days.put(day);
            a.put(new JSONObject().put("id",r.id).put("enabled",r.enabled).put("days",days)
                .put("hour",r.hour).put("minute",r.minute).put("auto_count",r.autoCount)
                .put("start_kind",r.resume?"resume":"anchor"));
        }return a;
    }
    static JSONObject syncScheduler(Context c)throws Exception{
        SharedPreferences p=prefs(c);
        JSONObject recovery=null,pending=null;
        long anchor=p.getLong(KEY_RECOVERY_ANCHOR,0);
        int recoveryCount=p.getInt(KEY_RECOVERY_COUNT,0);
        if(anchor>0)recovery=new JSONObject().put("anchor_at",anchor/1000)
            .put("at",p.getLong(KEY_RECOVERY_AT,0)/1000).put("auto_count",recoveryCount);
        long expected=p.getLong(KEY_RESUME_VERIFY,0),at=p.getLong(KEY_RESUME_NEXT_AT,0);
        String resume=p.getString(KEY_RESUME_PENDING_DAY,"");
        int count=p.getInt(KEY_RESUME_COUNT,0);
        boolean fromRecovery=false;
        if(expected<=0){
            resume="";expected=p.getLong(KEY_VERIFY_RESET,0);at=p.getLong(KEY_RECOVERY_AT,0);
            count=recoveryCount;fromRecovery=expected>0;
        }
        if(expected<=0){
            expected=p.getLong(KEY_CHAIN_VERIFY_RESET,0);at=p.getLong(KEY_CHAIN_VERIFY_AT,0);
            count=Math.max(0,chainRemaining(c)-1);
        }
        if(expected<=0){
            expected=p.getLong(KEY_AUTO_VERIFY,0);at=p.getLong(KEY_AUTO_VERIFY_AT,0);count=0;
        }
        if(expected>0)pending=new JSONObject().put("at",at/1000).put("expected_reset",expected/1000)
            .put("auto_count",count).put("from_recovery",fromRecovery).put("resume_date",nullable(resume));
        JSONObject overrides=new JSONObject(),old=new JSONObject(p.getString(ScheduleConfig.KEY_DAY_OVERRIDES,"{}"));
        for(java.util.Iterator<String> it=old.keys();it.hasNext();){
            String day=it.next();ScheduleConfig.DayOverride ov=ScheduleConfig.loadOverride(c,LocalDate.parse(day));
            overrides.put(day,new JSONObject().put("enabled",ov.enabled).put("rules",portableRules(ov.rules))
                .put("resume_auto_count",ov.resumeAutoCount==null?JSONObject.NULL:ov.resumeAutoCount));
        }
        JSONObject plan=new JSONObject().put("mode",MODE_AUTO.equals(mode(c))?"auto":mode(c))
            .put("missed_anchor_policy",missedPolicy(c)).put("rules",portableRules(ScheduleConfig.loadWeekly(c)))
            .put("overrides",overrides);
        return new JSONObject().put("chain_count",chainRemaining(c)).put("chain_reset",seconds(p,KEY_CHAIN_RESET))
            .put("chain_retry_at",seconds(p,KEY_CHAIN_RETRY_AT)).put("pending",pending==null?JSONObject.NULL:pending)
            .put("recovery",recovery==null?JSONObject.NULL:recovery).put("recovery_done_anchor",0)
            .put("resume_done_date",nullable(p.getString(KEY_RESUME_DONE_DAY,"")))
            .put("resume_retry_at",seconds(p,KEY_RESUME_NEXT_AT)).put("plan",plan)
            .put("armed_credit_id",isBankedResetArmed(c)?nullable(p.getString(KEY_BANKED_ARMED_ID,"")):JSONObject.NULL);
    }
    private static String creditOwner(String account)throws Exception{
        byte[] h=java.security.MessageDigest.getInstance("SHA-256").digest(
            ("CodexCredits bank owner v1\0"+account).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return android.util.Base64.encodeToString(h,android.util.Base64.NO_WRAP);
    }
    private static JSONObject syncCreditsRaw(Context c)throws Exception{
        String account=new SecureStore(c).get("account_id");
        if(account==null||account.isEmpty())return null;
        String owner=prefs(c).getString("sync_credits_owner","");
        if(!owner.isEmpty()&&!owner.equals(creditOwner(account)))return null;
        String raw=prefs(c).getString("sync_credits_json","");

        if(!raw.isEmpty())return new JSONObject(raw);
        Snapshot s=snapshot(c);
        if(s.resetCreditId.isEmpty()&&prefs(c).getLong(KEY_RESET_LAST_CHECK,0)<=0)return null;
        JSONArray a=new JSONArray();
        if(!s.resetCreditId.isEmpty())a.put(new JSONObject().put("id",s.resetCreditId)
            .put("title",s.resetTitle).put("description",s.resetDescription).put("expires_at",s.resetExpires));
        return new JSONObject().put("count",s.resetAvailableCount).put("available",a);
    }
    static JSONObject syncCredits(Context c)throws Exception{
        JSONObject raw=syncCreditsRaw(c);
        return raw==null?null:applyCreditState(c,raw);
    }
    static JSONObject syncSnapshot(Context c)throws Exception{
        JSONObject usage=LegacyBridge.quotaJson(snapshot(c));
        if(usage==null)return null;
        JSONObject credits=syncCredits(c);
        return new JSONObject().put("usage",usage).put("credits",credits==null?JSONObject.NULL:credits).put("scheduler",syncScheduler(c))
            .put("global",UsageHistory.portableGlobal(c));
    }
    private static long millis(JSONObject obj,String key){return obj.optLong(key,0)*1000L;}
    private static long isoMs(JSONObject obj,String key){
        try{return Instant.parse(obj.getString(key)).toEpochMilli();}catch(Exception e){return 0;}
    }
    static void applySyncSnapshot(Context c,JSONObject shared,boolean takeover)throws Exception{
        JSONObject u=shared.optJSONObject("usage"),credits=shared.optJSONObject("credits");
        JSONObject state=shared.optJSONObject("scheduler");
        SharedPreferences p=prefs(c);SharedPreferences.Editor ed=p.edit();
        boolean planChanged=false;
        if(u!=null&&isoMs(u,"checked_at")>=p.getLong(KEY_LAST_CHECK,0)){
            ed.putString(KEY_PLAN,u.optString("plan","")).putBoolean(KEY_ALLOWED,u.optBoolean("allowed",false))
                .putBoolean(KEY_LIMIT_REACHED,u.optBoolean("limit_reached",false))
                .putBoolean(KEY_PRIMARY_ACTIVE,!u.isNull("five_hour")).putBoolean(KEY_PRIMARY_CONFIRMED,u.optBoolean("primary_confirmed",false))
                .putLong(KEY_PRIMARY_USED,Double.doubleToLongBits(u.optDouble("five_hour",0)))
                .putLong(KEY_PRIMARY_RESET,isoMs(u,"five_reset")).putBoolean(KEY_SECONDARY_ACTIVE,!u.isNull("weekly"))
                .putLong(KEY_SECONDARY_USED,Double.doubleToLongBits(u.optDouble("weekly",0)))
                .putLong(KEY_SECONDARY_RESET,isoMs(u,"weekly_reset")).putLong(KEY_LAST_CHECK,isoMs(u,"checked_at"));
        }
        if(credits!=null)applyCreditState(c,credits);
        credits=syncCredits(c); // Only the independently merged list may affect an armed ID.
        UsageHistory.applyPortableGlobal(c,shared.optJSONObject("global"));
        if(state!=null){
            JSONObject plan=state.optJSONObject("plan");
            if(plan!=null){
                String m=plan.getString("mode");
                if(!"off".equals(m)&&!"auto".equals(m)&&!"custom".equals(m))throw new IllegalArgumentException("invalid sync mode");
                String newMode="auto".equals(m)?MODE_AUTO:m;
                String newPolicy=plan.optString("missed_anchor_policy",POLICY_NEXT_SLOT);
                String newWeekly=LegacyBridge.convertRules(plan.getJSONArray("rules")).toString();
                ed.putString(KEY_MODE,newMode).remove("scheduler_enabled");
                ed.putString(KEY_MISSED_POLICY,newPolicy);
                ed.putString(ScheduleConfig.KEY_WEEKLY,newWeekly);
                JSONObject overrides=plan.getJSONObject("overrides"), converted=new JSONObject();
                for(java.util.Iterator<String> it=overrides.keys();it.hasNext();){String d=it.next();JSONObject o=overrides.getJSONObject(d);
                    converted.put(d,new JSONObject().put("enabled",o.optBoolean("enabled"))
                        .put("rules",LegacyBridge.convertRules(o.getJSONArray("rules")))
                        .put("resumeAutoCount",o.opt("resume_auto_count")));}
                String newOverrides=converted.toString();
                ed.putString(ScheduleConfig.KEY_DAY_OVERRIDES,newOverrides);
                planChanged=ScheduleDelivery.planChanged(mode(c),newMode,missedPolicy(c),newPolicy,
                    p.getString(ScheduleConfig.KEY_WEEKLY,"[]"),newWeekly,
                    p.getString(ScheduleConfig.KEY_DAY_OVERRIDES,"{}"),newOverrides);
                if(planChanged)ed.putLong(KEY_SYNC_PLAN_REVISION,p.getLong(KEY_SYNC_PLAN_REVISION,0)+1)
                    .remove("sync_grace_alarm");
            }
            ed.putInt(KEY_CHAIN_REMAINING,Math.max(0,state.optInt("chain_count",0)))
                .putLong(KEY_CHAIN_RESET,millis(state,"chain_reset")).putLong(KEY_CHAIN_RETRY_AT,millis(state,"chain_retry_at"))
                .putString(KEY_RESUME_DONE_DAY,state.isNull("resume_done_date")?"":state.optString("resume_done_date"))
                .putLong(KEY_RESUME_NEXT_AT,millis(state,"resume_retry_at"));
            if(state.has("armed_credit_id")){
                boolean armed=!state.isNull("armed_credit_id");
                // Never replace a locally armed exact credit with a different
                // credit. Remote empty state also cannot revoke a local choice.
                if(armed&&!isBankedResetArmed(c)&&credits!=null){
                    JSONArray available=credits.getJSONArray("available");
                    String id=state.getString("armed_credit_id");
                    for(int i=0;i<available.length();i++)
                        if(id.equals(available.getJSONObject(i).optString("id")))
                            ed.putBoolean(KEY_BANKED_ARMED,true).putString(KEY_BANKED_ARMED_ID,id);
                }
                if(!armed&&credits!=null&&isBankedResetArmed(c)){
                    String local=p.getString(KEY_BANKED_ARMED_ID,"");
                    JSONArray available=credits.getJSONArray("available");
                    boolean exists=false;for(int i=0;i<available.length();i++)
                        if(local.equals(available.getJSONObject(i).optString("id")))exists=true;
                    if(!exists)ed.remove(KEY_BANKED_ARMED).remove(KEY_BANKED_ARMED_ID);
                }
            }
            JSONObject rec=state.optJSONObject("recovery"),pen=state.optJSONObject("pending");
            ed.putLong(KEY_RECOVERY_ANCHOR,rec==null?0:millis(rec,"anchor_at"))
                .putLong(KEY_RECOVERY_AT,rec==null?0:millis(rec,"at")).putInt(KEY_RECOVERY_COUNT,rec==null?0:rec.optInt("auto_count"));
            // Remove stale local schedule only after a newer authenticated snapshot.
            ed.remove(KEY_AUTO_VERIFY).remove(KEY_CHAIN_VERIFY_RESET).remove(KEY_VERIFY_RESET).remove(KEY_RESUME_VERIFY);
            if(pen!=null){
                long expected=millis(pen,"expected_reset"),at=millis(pen,"at");
                if(!pen.isNull("resume_date")){
                    ed.putString(KEY_RESUME_PENDING_DAY,pen.getString("resume_date")).putInt(KEY_RESUME_COUNT,pen.optInt("auto_count"))
                        .putLong(KEY_RESUME_VERIFY,expected).putLong(KEY_RESUME_NEXT_AT,at);
                }else if(pen.optBoolean("from_recovery",false)){
                    ed.putLong(KEY_VERIFY_RESET,expected).putLong(KEY_RECOVERY_AT,at);
                }else if(MODE_AUTO.equals(p.getString(KEY_MODE,MODE_OFF))||plan!=null&&"auto".equals(plan.optString("mode"))){
                    ed.putLong(KEY_AUTO_VERIFY,expected).putLong(KEY_AUTO_VERIFY_AT,at);
                }else{
                    ed.putLong(KEY_CHAIN_VERIFY_RESET,expected).putLong(KEY_CHAIN_VERIFY_AT,at)
                        .putInt(KEY_CHAIN_REMAINING,pen.optInt("auto_count")+1);
                }
            }
        }
        if(!ed.commit())throw new IllegalStateException("同步快照儲存失敗");
        // The native scheduler does not use the WebView's Rust replan().
        // Recompute the alarm from the newly saved plan and its imported
        // runtime state, but do not clear chain/pending or make a quota POST.
        // Unchanged plans must keep an already due backup/grace wake intact.
        if(planChanged)reschedule(c);
    }

    static void scheduleQuotaSampling(Context c){
        if(!new CodexClient(c).signedIn())return;
        JobScheduler js=(JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if(js==null)return;
        boolean armed=isBankedResetArmed(c);
        long delay=ScheduleDelivery.samplingInterval(DeviceSync.follower(c),armed,samplingMinutes(c))*60_000L;
        // Catch up bounded history pages quickly without increasing steady
        // background sampling. Offline errors retain the normal interval.
        if(DeviceSync.historyBacklog(c))delay=Math.min(delay,60_000L);
        JobInfo job=new JobInfo.Builder(SAMPLE_JOB_ID,
                new ComponentName(c,SamplingJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(delay)
                .setOverrideDeadline(delay+(armed?1:5)*60_000L)
                .setPersisted(true)
                .build();
        if(js.schedule(job)!=JobScheduler.RESULT_SUCCESS)record(c,"採樣 Job 未能排入 Android 排程");
    }

    static void runQuotaSample(Context c){
        prefs(c).edit().putLong(KEY_LAST_SAMPLING_ATTEMPT,System.currentTimeMillis()).apply();
        try{
            CodexClient cli=new CodexClient(c);
            if(!cli.signedIn())return;
            boolean lead=DeviceSync.beforeBackground(c);
            if(!lead){
                Snapshot shared=snapshot(c);
                // PC normally performs the armed reset. A due banked reset is
                // checked on the phone as fallback rather than lost if the PC
                // missed the operation. Always target the previously armed ID.
                boolean due=isBankedResetArmed(c)&&(shared.limitReached||
                    shared.primaryActive&&shared.primaryUsed>=99.999||
                    shared.secondaryActive&&shared.secondaryUsed>=99.999);
                long since=prefs(c).getLong("sync_banked_due_at",0);
                if(!due){prefs(c).edit().remove("sync_banked_due_at").apply();return;}
                if(since==0){prefs(c).edit().putLong("sync_banked_due_at",System.currentTimeMillis()).apply();return;}
                if(System.currentTimeMillis()-since<90_000L)return;
            }
            CodexClient.Quota q=cli.getQuota();
            storeQuota(c,q,false);
            refreshResetCredits(c,cli,false);
            if(maybeConsumeArmedBankedReset(c,q))q=cli.getQuota();
            UsageHistory.refreshGlobalResetStats(c,false);
            reconcileAfterQuota(c,q);
            DeviceSync.afterSample(c);
        }catch(Exception e){
            record(c,"用量採樣失敗: "+safe(e));
        }
    }

    private static void recordConfirmedWindow(Context c,long reset){
        if(reset>0)UsageHistory.addEvent(c,"trigger","5h 視窗啟動已確認 · reset="+Instant.ofEpochMilli(reset),"Android quota");
    }

    private static void record(Context c,String message){
        note(c,message);
        UsageHistory.addEvent(c,"scheduler",message,"Android");
    }

    private static String quotaHistorySummary(CodexClient.Quota q){
        String p=q.primary==null?"5h —":
                String.format(Locale.TAIWAN,"5h %.0f%%",Math.max(0,100-q.primary.usedPercent));
        String w=q.secondary==null?"週 —":
                String.format(Locale.TAIWAN,"週 %.0f%%",Math.max(0,100-q.secondary.usedPercent));
        return p+" · "+w;
    }

    private static String quotaNotification(CodexClient.Quota q){
        String p=q.primary==null?"5 小時：未啟動":
                String.format(Locale.TAIWAN,"5 小時剩餘 %.0f%%，重置 %s",
                        Math.max(0,100-q.primary.usedPercent),formatTime(q.primary.resetAt*1000L));
        String w=q.secondary==null?"週用量：無資料":
                String.format(Locale.TAIWAN,"週用量剩餘 %.0f%%，重置 %s",
                        Math.max(0,100-q.secondary.usedPercent),formatTime(q.secondary.resetAt*1000L));
        return p+"\n"+w;
    }

    private static String safe(Exception e){
        String m=e.getMessage();
        return e.getClass().getSimpleName()+(m==null?"":": "+m);
    }

    private static void notifyNtfy(Context c,String title,String body){
        // On-device notifications are primary; ntfy is an optional secondary channel.
        AndroidNotifications.post(c,title,body);
        if(!ntfyUrl(c).isEmpty())sendNtfyOnly(c,title,body);
    }

    private static void sendNtfyOnly(Context c,String title,String body){
        String u=ntfyUrl(c);
        if(u.isEmpty())return;
        try{
            new CodexClient(c).sendNtfy(u,UiLocale.text(c,title),UiLocale.text(c,body));
            prefs(c).edit().putString(KEY_NTFY_LAST,
                    formatTime(System.currentTimeMillis())+" · 已送出").apply();
        }catch(Exception e){
            String msg="ntfy 發送失敗: "+safe(e);
            prefs(c).edit().putString(KEY_NTFY_LAST,
                    formatTime(System.currentTimeMillis())+" · "+msg).apply();
            note(c,msg);
        }
    }
}
