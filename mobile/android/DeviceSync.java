package com.christorng.androidcodextools;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.*;

/** Optional account-local encrypted relay. Only derived credentials leave the device. */
final class DeviceSync {
    private static final String CONFIG="device_sync_v1";
    private static final String PREFS="device_sync_state_v1";
    private static final String HISTORY_SCOPE="device_sync_history_scope_v1";
    private static final int RECORDS_PER_PAGE=100;
    private static final int FOREGROUND_PAGES=24;
    private static final long FOREGROUND_BUDGET_MS=25_000L;
    private static final String HISTORY_MIGRATED="history_backfill_v2";
    private static final OkHttpClient HTTP=new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(15,TimeUnit.SECONDS).build();
    private static final MediaType JSON=MediaType.get("application/json; charset=utf-8");

    private static SharedPreferences prefs(Context c){return c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);}
    private static JSONObject cfg(Context c) {
        try {String s=new SecureStore(c).get(CONFIG); return s==null?null:new JSONObject(s);}
        catch(Exception e){return null;}
    }
    static boolean enabled(Context c){return prefs(c).getBoolean("enabled",false);}
    private static JSONObject checked(Context c) throws Exception {
        JSONObject v=cfg(c);
        String a=new SecureStore(c).get("account_id");
        if(v==null || a==null || !a.equals(v.optString("account")))throw new IllegalStateException("同步需以相同帳號重新配對");
        return v;
    }
    private static byte[] digest(String value)throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    }
    private static String hex(byte[] b){StringBuilder out=new StringBuilder();for(byte v:b)out.append(String.format(java.util.Locale.ROOT,"%02x",v&255));return out.toString();}
    // The relay can serve multiple accounts with one code. Never upload
    // retained history from a previous known account into another room.
    private static long bindHistoryScope(Context c,String account)throws Exception{
        SharedPreferences scope=c.getSharedPreferences(HISTORY_SCOPE,Context.MODE_PRIVATE);
        String tag=hex(digest("CodexCredits local owner v1\0"+account));
        String old=scope.getString("owner","");
        long since=scope.getLong("since",0);
        if(!tag.equals(old)){
            if(!old.isEmpty())since=System.currentTimeMillis();
            if(!scope.edit().putString("owner",tag).putLong("since",since).commit())
                throw new IllegalStateException("歷程帳號儲存失敗");
        }
        return since;
    }
    private static String auth(JSONObject c)throws Exception{return hex(digest("CodexCredits sync v1 auth\0"+c.getString("code")));}
    private static String room(JSONObject c)throws Exception{return hex(digest("CodexCredits sync v1 room\0"+c.getString("account")+"\0"+c.getString("code")));}
    private static byte[] key(JSONObject c)throws Exception{return digest("CodexCredits sync v1 data\0"+c.getString("account")+"\0"+c.getString("code"));}
    private static String identity(JSONObject c,String s)throws Exception {
        Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key(c),"HmacSHA256"));
        return hex(m.doFinal(s.getBytes(StandardCharsets.UTF_8)));
    }
    private static String encrypt(JSONObject c,JSONObject data)throws Exception {
        byte[] nonce=new byte[12];new SecureRandom().nextBytes(nonce);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key(c),"AES"),new GCMParameterSpec(128,nonce));
        byte[] encrypted=cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8));
        byte[] packed=new byte[nonce.length+encrypted.length];
        System.arraycopy(nonce,0,packed,0,nonce.length);System.arraycopy(encrypted,0,packed,nonce.length,encrypted.length);
        return Base64.encodeToString(packed,Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);
    }
    private static JSONObject decrypt(JSONObject c,String value)throws Exception {
        byte[] packed=Base64.decode(value,Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);
        if(packed.length<28)throw new IllegalArgumentException("同步資料格式錯誤");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key(c),"AES"),new GCMParameterSpec(128,packed,0,12));
        return new JSONObject(new String(cipher.doFinal(packed,12,packed.length-12),StandardCharsets.UTF_8));
    }
    private static JSONObject post(JSONObject config,String path,JSONObject payload)throws Exception {
        payload.put("room",room(config)).put("device",config.getString("device")).put("platform","mobile");
        Request request=new Request.Builder().url(config.getString("endpoint")+path)
            .header("Authorization","Bearer "+auth(config))
            .post(RequestBody.create(payload.toString(),JSON)).build();
        try(Response response=HTTP.newCall(request).execute()){
            if(!response.isSuccessful()||response.body()==null)throw new IllegalStateException("同步 HTTP "+response.code());
            return new JSONObject(response.body().string());
        }
    }
    static synchronized String configure(Context ctx,String json){
        try {
            JSONObject arg=new JSONObject(json);
            String account=new SecureStore(ctx).get("account_id");
            if(account==null||!new CodexClient(ctx).signedIn())throw new IllegalStateException("請先登入");
            String code=arg.getString("code").toLowerCase(java.util.Locale.ROOT);
            if(!code.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("配對碼須為 64 位十六進位字元");
            HttpUrl url=HttpUrl.get(arg.getString("endpoint"));
            if(!url.isHttps()||!url.username().isEmpty()||!url.password().isEmpty()||url.query()!=null||url.fragment()!=null)
                throw new IllegalArgumentException("同步端點必須為 HTTPS");
            String endpoint=url.toString().replaceAll("/+$","");
            JSONObject old=cfg(ctx);
            String device=old!=null&&account.equals(old.optString("account"))?old.getString("device"):UUID.randomUUID().toString();
            JSONObject config=new JSONObject().put("account",account).put("endpoint",endpoint).put("code",code).put("device",device);
            // Check the shared service before replacing a saved pairing.
            post(config,"/v1/exchange",new JSONObject().put("after",0).put("records",new JSONArray()));
            long since=bindHistoryScope(ctx,account);
            new SecureStore(ctx).put(CONFIG,config.toString());
            prefs(ctx).edit().clear().putBoolean("enabled",true).putLong("paired_at",System.currentTimeMillis())
                .putLong("upload_from",arg.optBoolean("includeHistory",false)?since:System.currentTimeMillis())
                .putBoolean(HISTORY_MIGRATED,true).commit();
            exchange(ctx,false,FOREGROUND_PAGES,FOREGROUND_BUDGET_MS);
            Scheduler.scheduleQuotaSampling(ctx);
        }catch(Exception e){error(ctx,e);}
        return status(ctx);
    }
    static synchronized String disable(Context c){
        try{new SecureStore(c).put(CONFIG,null);prefs(c).edit().clear().commit();Scheduler.scheduleQuotaSampling(c);}
        catch(Exception e){error(c,e);}
        return status(c);
    }
    static synchronized void accountChanged(Context c,String newAccount){
        JSONObject config=cfg(c);
        try{
            String previous=new SecureStore(c).get("account_id");
            if(!java.util.Objects.equals(previous,newAccount))Scheduler.clearCreditState(c);
            if(previous!=null&&!previous.isEmpty())bindHistoryScope(c,previous);
            if(newAccount!=null&&!newAccount.isEmpty())bindHistoryScope(c,newAccount);
        }catch(Exception e){error(c,e);}
        if(config!=null&&!config.optString("account").equals(newAccount)){
            try{new SecureStore(c).put(CONFIG,null);prefs(c).edit().clear().commit();}
            catch(Exception e){error(c,e);}
        }
    }
    private static void error(Context c,Exception e){
        // Never surface URL, encrypted payload, token, or account identifier.
        prefs(c).edit().putString("error","同步暫不可用："+e.getClass().getSimpleName()).putBoolean("leader",false).apply();
    }
    // One-time migration of existing pairs. The old uploader sent only 40
    // rows/poll and could omit retained history indefinitely. Rewind only an
    // already known same-account scope; never broaden an unknown scope.
    private static long historyCutoff(Context c,JSONObject config,SharedPreferences p,boolean migrate)throws Exception{
        SharedPreferences scope=c.getSharedPreferences(HISTORY_SCOPE,Context.MODE_PRIVATE);
        String tag=hex(digest("CodexCredits local owner v1\0"+config.getString("account")));
        boolean known=tag.equals(scope.getString("owner",""));
        long scopedSince=known?scope.getLong("since",0):Long.MAX_VALUE;
        long from=p.getLong("upload_from",Long.MAX_VALUE);
        if(!p.getBoolean(HISTORY_MIGRATED,false)&&known)from=scopedSince;
        long result=Math.max(from,scopedSince);
        if(migrate){
            long verifiedSince=bindHistoryScope(c,config.getString("account"));
            // Prior history without a bound owner is not assumed to belong
            // to this account. Newly observed records are safe.
            result=known?Math.max(from,verifiedSince):Math.max(p.getLong("upload_from",System.currentTimeMillis()),verifiedSince);
            if(!p.getBoolean(HISTORY_MIGRATED,false)){
                if(!p.edit().putBoolean(HISTORY_MIGRATED,true).putLong("upload_from",result)
                    .putLong("upload_watermark",result).remove("sent").remove("upload_revision")
                    .putBoolean("upload_more",true).putBoolean("download_more",true)
                    .putLong("cursor",0).commit())throw new IllegalStateException("同步歷程遷移失敗");
            }
        }
        return result;
    }
    private static boolean pending(Context c){
        SharedPreferences p=prefs(c);
        return enabled(c)&&(!p.getBoolean(HISTORY_MIGRATED,false)
            ||p.getBoolean("upload_more",true)||p.getBoolean("download_more",true)
            ||p.getLong("upload_revision",-1)!=UsageHistory.localRevision(c));
    }
    static boolean historyBacklog(Context c){
        SharedPreferences p=prefs(c);
        return enabled(c)&&(!p.getBoolean(HISTORY_MIGRATED,false)||p.getBoolean("upload_more",false)||p.getBoolean("download_more",false))
            &&p.getLong("updated",0)>0&&p.getString("error","").isEmpty();
    }
    private static boolean validLease(SharedPreferences p){
        return p.getLong("leader_local_until",0)>System.currentTimeMillis();
    }
    static String status(Context c){
        try{
            JSONObject config=cfg(c);SharedPreferences p=prefs(c);
            boolean paired=false;
            if(enabled(c)){try{checked(c);paired=true;}catch(Exception ignored){}}
            boolean healthy=paired&&p.getString("error","").isEmpty()&&validLease(p);
            boolean hasMore=paired&&pending(c);
            long cutoff=paired?historyCutoff(c,config,p,false):Long.MAX_VALUE;
            return new JSONObject().put("enabled",enabled(c)).put("paired",paired)
              .put("endpoint",config==null?"":config.optString("endpoint"))
              .put("role",!enabled(c)?"disabled":healthy?p.getString("role","offline"):"offline")
              .put("leader",!healthy||p.getString("leader_platform","").isEmpty()?JSONObject.NULL:
                    "mobile".equals(p.getString("leader_platform",""))?"android":"desktop")
              .put("leader_expires_at",healthy?p.getLong("leader_expires_at",0):JSONObject.NULL)
              .put("updated_at",p.getLong("updated",0)/1000).put("error",p.getString("error",""))
              .put("uploaded",p.getInt("uploaded",0)).put("downloaded",p.getInt("downloaded",0))
              .put("backlog",p.getInt("backlog",0)).put("has_more",hasMore)
              .put("history_imported",p.getInt("history_imported",0))
              .put("history_complete",healthy&&!hasMore)
              .put("history_since_ms",cutoff==Long.MAX_VALUE?JSONObject.NULL:cutoff)
              .put("version",c.getPackageManager().getPackageInfo(c.getPackageName(),0).versionName).toString();
        }catch(Exception ignored){return "{}";}
    }
    static boolean follower(Context c){
        SharedPreferences p=prefs(c);
        return ScheduleDelivery.liveFollower(enabled(c),p.getString("role","offline"),
            p.getString("error","").isEmpty(),validLease(p));
    }
    static boolean beforeBackground(Context c){
        if(!enabled(c))return true;
        // Do not spend a whole alarm-delivery wake draining history.
        try {return exchange(c,false,1,0);}catch(Exception e){error(c,e);return true;}
    }
    static boolean beforeForeground(Context c){
        // A cached leader can be preempted by a desktop before its lease
        // expires. Every explicit refresh must obtain the current leader.
        return beforeBackground(c);
    }
    static void afterSample(Context c){
        if(!enabled(c))return;
        try{exchange(c,true,2,5_000L);}catch(Exception e){error(c,e);}
    }
    static synchronized String syncNow(Context c){
        if(enabled(c)){
            try{exchange(c,true,FOREGROUND_PAGES,FOREGROUND_BUDGET_MS);Scheduler.scheduleQuotaSampling(c);}
            catch(Exception e){error(c,e);}
        }
        return status(c);
    }
    static synchronized String syncHistory(Context c,String json){
        if(!enabled(c))return status(c);
        try{
            JSONObject config=checked(c);SharedPreferences p=prefs(c);
            long cutoff=historyCutoff(c,config,p,true);
            JSONObject payload=new JSONObject(json);
            if(cutoff==Long.MAX_VALUE||payload.getLong("history_since_ms")!=cutoff)
                throw new IllegalStateException("同步歷程帳號範圍已變更");
            JSONArray incoming=payload.getJSONArray("records");
            if(incoming.length()>20_000)throw new IllegalArgumentException("同步本機歷程批次超限");
            List<JSONObject> rows=new ArrayList<>();
            for(int i=0;i<incoming.length();i++){
                JSONObject row=incoming.getJSONObject(i);
                if("sample".equals(row.optString("type"))&&row.getLong("at")>=cutoff)rows.add(row);
            }
            int added=UsageHistory.mergeLocalSync(c,rows,cutoff);
            p.edit().putInt("history_imported",added).apply();
            if(added>0){
                // Explicitly imported local SQLite history may precede the
                // current upload watermark. Server record IDs are idempotent.
                if(!p.edit().putLong("upload_watermark",cutoff).remove("sent")
                    .remove("upload_revision").putBoolean("upload_more",true).commit())
                    throw new IllegalStateException("同步本機歷程索引失敗");
            }
        }catch(Exception e){error(c,e);}
        return status(c);
    }
    private static JSONObject sample(UsageHistory.Sample s)throws Exception{
        return new JSONObject().put("type","sample").put("at",s.at)
            .put("primaryUsed",Double.isFinite(s.primaryUsed)?s.primaryUsed:JSONObject.NULL)
            .put("weeklyUsed",Double.isFinite(s.weeklyUsed)?s.weeklyUsed:JSONObject.NULL)
            .put("primaryConfirmed",s.primaryConfirmed).put("primaryReset",s.primaryReset>0?s.primaryReset/1000:JSONObject.NULL)
            .put("weeklyReset",s.weeklyReset>0?s.weeklyReset/1000:JSONObject.NULL)
            .put("bankedCount",s.bankedCount<0?JSONObject.NULL:s.bankedCount);
    }
    private static JSONObject event(UsageHistory.Event e)throws Exception{
        return new JSONObject().put("type","event").put("at",e.at).put("eventType",e.type)
            .put("label",e.label).put("source",e.source);
    }
    private static String recordIdentity(JSONObject data)throws Exception{
        if("sample".equals(data.getString("type")))return "sample\0"+data.getLong("at");
        return "event\0"+data.getLong("at")+"\0"+data.getString("eventType")+"\0"+data.getString("label")+"\0"+data.getString("source");
    }
    private static synchronized boolean exchange(Context c,boolean publish,int maxPages,long budgetMs) throws Exception{
        JSONObject config=checked(c);SharedPreferences p=prefs(c);
        long cutoff=historyCutoff(c,config,p,true);
        long start=android.os.SystemClock.elapsedRealtime();
        int uploaded=0,downloaded=0;
        boolean isLeader=false;
        for(int page=0;page<maxPages;page++){
            Page outcome=exchangePage(c,config,p,cutoff,publish&&page==0,uploaded,downloaded);
            isLeader=outcome.isLeader;uploaded+=outcome.uploaded;downloaded+=outcome.downloaded;
            if(!outcome.hasMore||android.os.SystemClock.elapsedRealtime()-start>=budgetMs)break;
        }
        return isLeader;
    }
    private static final class Page {
        final boolean isLeader,hasMore;
        final int uploaded,downloaded;
        Page(boolean lead,boolean more,int up,int down){isLeader=lead;hasMore=more;uploaded=up;downloaded=down;}
    }
    private static Page exchangePage(Context c,JSONObject config,SharedPreferences p,long cutoff,boolean publish,int uploaded,int downloaded)throws Exception{
        long after=p.getLong("cursor",0),watermark=Math.max(p.getLong("upload_watermark",cutoff),cutoff);
        Set<String> sent=new HashSet<>(p.getStringSet("sent",new HashSet<>()));
        List<JSONObject> local=new ArrayList<>();
        long revision=UsageHistory.localRevision(c);
        if(revision!=p.getLong("upload_revision",-1)||p.getBoolean("upload_more",true)){
            for(UsageHistory.Sample s:UsageHistory.loadSamples(c))if(!s.syncOrigin&&s.at>=watermark)local.add(sample(s));
            for(UsageHistory.Event e:UsageHistory.loadEvents(c))if(!e.syncOrigin&&e.at>=watermark)local.add(event(e));
        }
        local.sort(Comparator.comparingLong(o->o.optLong("at")));
        JSONArray records=new JSONArray();Set<String> newSent=new HashSet<>(sent);
        JSONObject creditRecord=CreditSyncState.record(Scheduler.syncCredits(c));
        String creditFingerprint="";
        boolean sentCredits=false;
        if(creditRecord!=null){
            JSONObject logical=new JSONObject(creditRecord.getJSONObject("credits").toString());
            logical.remove("checked_at");
            creditFingerprint=hex(digest(logical.toString()));
            if(!creditFingerprint.equals(p.getString("credit_state_sent",""))){
                String id=identity(config,recordIdentity(creditRecord));
                records.put(new JSONObject().put("id",id).put("cipher",encrypt(config,creditRecord)));
                sentCredits=true;
            }
        }
        long newest=watermark;
        int remaining=0;
        for(int i=0;i<local.size();i++){
            JSONObject item=local.get(i);
            long at=item.getLong("at");
            String id=identity(config,recordIdentity(item));
            if(at==watermark&&sent.contains(id))continue;
            if(records.length()>=RECORDS_PER_PAGE){remaining=local.size()-i;break;}
            records.put(new JSONObject().put("id",id).put("cipher",encrypt(config,item)));
            if(at>newest){newest=at;newSent.clear();}
            newSent.add(id);
        }
        boolean uploadMore=remaining>0;
        JSONObject payload=new JSONObject().put("after",after).put("records",records);
        if(publish&&p.getBoolean("leader",false)){
            JSONObject snapshot=Scheduler.syncSnapshot(c);
            if(snapshot!=null && Scheduler.snapshot(c).lastCheckMs>=p.getLong("paired_at",Long.MAX_VALUE))payload.put("snapshot",new JSONObject().put("epoch",p.getLong("epoch",0))
                 .put("version",p.getLong("snapshot_version",0)).put("cipher",encrypt(config,snapshot)));
        }
        JSONObject result=post(config,"/v1/exchange",payload);
        JSONArray inbound=result.getJSONArray("records");List<JSONObject> imports=new ArrayList<>();
        for(int i=0;i<inbound.length();i++){
            JSONObject row=inbound.getJSONObject(i);
            JSONObject data=decrypt(config,row.getString("cipher"));
            if(!identity(config,recordIdentity(data)).equals(row.getString("id")))throw new IllegalStateException("同步資料驗證失敗");
            if(CreditSyncState.RECORD.equals(data.optString("eventType"))){
                JSONObject credits=data.optJSONObject("credits");
                if(credits!=null)Scheduler.applyCreditState(c,credits);
            }else{
                imports.add(data);
                if(data.optLong("at")==newest)newSent.add(row.getString("id"));
            }
        }
        if(!imports.isEmpty())UsageHistory.mergeSync(c,imports);
        JSONObject leader=result.optJSONObject("leader"),snapshot=result.optJSONObject("snapshot");
        boolean isLeader=result.optBoolean("is_leader",false),wasLeader=p.getBoolean("leader",false);
        long version=snapshot==null?0:snapshot.getLong("version");
        if((!isLeader||!wasLeader)&&snapshot!=null && version>p.getLong("snapshot_version",0))
            Scheduler.applySyncSnapshot(c,decrypt(config,snapshot.getString("cipher")),isLeader);
        JSONObject action=result.optJSONObject("action");
        boolean downloadMore=result.optBoolean("more",false);
        long serverTime=result.getLong("server_time"),expires=leader==null?0:leader.optLong("expires_at",0);
        long now=System.currentTimeMillis();
        SharedPreferences.Editor edit=p.edit().putStringSet("sent",newSent).putLong("upload_watermark",newest)
            .putLong("upload_revision",revision).putBoolean("upload_more",uploadMore).putBoolean("download_more",downloadMore)
            .putLong("cursor",result.getLong("cursor")).putInt("backlog",remaining)
            .putInt("uploaded",uploaded+records.length()).putInt("downloaded",downloaded+inbound.length())
            .putBoolean("leader",isLeader).putString("role",isLeader?"leader":"follower")
            .putString("leader_device",leader==null?"":leader.optString("device"))
            .putString("leader_platform",leader==null?"":leader.optString("platform"))
            .putLong("leader_expires_at",expires).putLong("leader_local_until",now+Math.max(0,expires-serverTime)*1000L)
            .putLong("epoch",leader==null?0:leader.optLong("epoch"))
            .putLong("snapshot_version",version).putLong("updated",now).putString("error","");
        if(sentCredits)edit.putString("credit_state_sent",creditFingerprint);
        if(action==null)edit.remove("action");else edit.putString("action",action.toString());
        if(!edit.commit())throw new IllegalStateException("同步狀態儲存失敗");
        return new Page(isLeader,uploadMore||downloadMore,records.length(),inbound.length());
    }
    static final class Action {
        final JSONObject config;final String id,kind;final JSONObject proof;
        Action(JSONObject c,String i,String k,JSONObject p){config=c;id=i;kind=k;proof=p;}
    }
    static synchronized Action begin(Context c,String kind,boolean manual,JSONObject proof)throws Exception{
        if(!enabled(c))return null;
        // Best-effort arbitration only. Fresh official eligibility remains
        // authoritative if coordination is unavailable, late, or ambiguous.
        try{
        JSONObject config=checked(c);
        String id=identity(config,kind+"\0"+("banked".equals(kind)?proof.getString("credit_id"):UUID.randomUUID()));
        JSONObject payload=new JSONObject().put("op","begin").put("id",id).put("kind",kind)
            .put("manual",manual).put("proof",encrypt(config,proof));
        JSONObject result=post(config,"/v1/action",payload);
        JSONObject saved=result.optJSONObject("action");
        if(saved!=null)prefs(c).edit().putString("action",saved.toString()).commit();
        if(!result.optBoolean("granted",false))return null;
        checked(c);
        return new Action(config,id,kind,proof);
        }catch(Exception e){error(c,e);return null;}
    }
    static synchronized void finish(Context c,Action action,String status){
        if(action==null)return;
        try{
            JSONObject result=post(action.config,"/v1/action",new JSONObject().put("op","finish").put("id",action.id)
                .put("kind",action.kind).put("status",status).put("proof",encrypt(action.config,action.proof)));
            JSONObject saved=result.optJSONObject("action");
            if(saved==null)prefs(c).edit().remove("action").apply();
            else prefs(c).edit().putString("action",saved.toString()).apply();
        }catch(Exception e){error(c,e);}
    }
    static synchronized void resolveFive(Context c,CodexClient.Quota q){
        if(!enabled(c)||q.primary==null||q.primary.usedPercent<=0.0001)return;
        try{
            JSONObject config=checked(c);String raw=prefs(c).getString("action","");
            if(raw.isEmpty())return;
            JSONObject action=new JSONObject(raw);
            if(!"five".equals(action.optString("kind"))||!("uncertain".equals(action.optString("status"))||"pending".equals(action.optString("status"))))return;
            JSONObject proof=decrypt(config,action.getString("proof"));
            long expected=proof.getLong("expected_reset"),prior=proof.optLong("prior_reset");
            if(Math.abs(q.primary.resetAt-expected)>180||q.primary.resetAt<=prior+90&&q.primary.resetAt*1000L<=System.currentTimeMillis())return;
            resolve(c,config,action,proof);
        }catch(Exception e){error(c,e);}
    }
    private static void resolve(Context c,JSONObject config,JSONObject action,JSONObject proof)throws Exception{
        boolean own=config.getString("device").equals(action.optString("device"));
        if(!own&&!prefs(c).getBoolean("leader",false))return;
        JSONObject result=post(config,"/v1/action",new JSONObject().put("op",own?"finish":"resolve")
            .put("id",action.getString("id")).put("kind",action.getString("kind"))
            .put("status","confirmed").put("proof",encrypt(config,proof)));
        if(result.optBoolean("ok",false))prefs(c).edit().remove("action").apply();
    }
    static synchronized void resolveBanked(Context c,CodexClient.ResetCredits credits){
        // Absence alone may mean expiration rather than redemption: leave ambiguous
        // banked operations locked rather than assuming a mutation took place.
    }
}
