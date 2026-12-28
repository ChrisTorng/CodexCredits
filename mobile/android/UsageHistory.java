package com.christorng.androidcodextools;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class UsageHistory {
    private static final String KEY_SAMPLES="usage_samples_v1";
    private static final String KEY_EVENTS="usage_history_events_v1";
    private static final String KEY_LOCAL_REVISION="usage_history_local_revision";
    static long localRevision(Context c){return prefs(c).getLong(KEY_LOCAL_REVISION,0);}
    private static void localChanged(Context c){prefs(c).edit().putLong(KEY_LOCAL_REVISION,localRevision(c)+1).apply();}
    private static long retentionMs(Context c){
        // Same bound and default as the shared Rust Settings.
        long days=Math.max(1L,Math.min(3650L,prefs(c).getInt("history_retention_days",8)));
        return days*24*60*60_000L;
    }
    private static final String RESET_API="https://codex-reset.com/api/timeline";
    private static final String FORECAST_API="https://codex-reset.com/api/forecast";
    private static final String KEY_GLOBAL_STATS="global_reset_stats_v1";
    private static final String KEY_GLOBAL_STATS_AT="global_reset_stats_at_v1";

    static final class Sample {
        final long at;
        final double primaryUsed,weeklyUsed;
        final boolean primaryConfirmed;
        final long primaryReset,weeklyReset;
        final int bankedCount;
        final boolean syncOrigin;

        Sample(long at,double p,double w,boolean confirmed,long pr,long wr,int banked){
            this(at,p,w,confirmed,pr,wr,banked,false);
        }
        Sample(long at,double p,double w,boolean confirmed,long pr,long wr,int banked,boolean remote){
            this.at=at;primaryUsed=p;weeklyUsed=w;primaryConfirmed=confirmed;
            primaryReset=pr;weeklyReset=wr;bankedCount=banked;syncOrigin=remote;
        }
    }

    static final class GlobalResetStats {
        final long lastResetAt;
        final double ageDays,avgDays,medianDays;
        final int p24,p48;
        final long medianEstimateAt;
        final String forecastCheckedAt,announcedDeadlineAt,announcementPostAt,timelineCheckedAt;
        final JSONArray verifiedResetTimes;
        GlobalResetStats(long last,double age,double avg,double median,int p24,int p48,long estimate,String checked,String deadline,String post,String timelineChecked,JSONArray resetTimes){
            this.lastResetAt=last;this.ageDays=age;this.avgDays=avg;this.medianDays=median;
            this.p24=p24;this.p48=p48;this.medianEstimateAt=estimate;
            this.forecastCheckedAt=checked;this.announcedDeadlineAt=deadline;this.announcementPostAt=post;this.timelineCheckedAt=timelineChecked;this.verifiedResetTimes=resetTimes;
        }
    }

    static final class Event {
        final long at;
        final String type,label,source;
        final boolean syncOrigin;
        Event(long at,String type,String label,String source){
            this(at,type,label,source,false);
        }
        Event(long at,String type,String label,String source,boolean remote){
            this.at=at;this.type=type;this.label=label;this.source=source;syncOrigin=remote;
        }
    }

    private UsageHistory(){}

    static synchronized void recordSnapshot(Context c,Scheduler.Snapshot s){
        long now=System.currentTimeMillis();
        List<Sample> samples=loadSamples(c);
        Sample prev=samples.isEmpty()?null:samples.get(samples.size()-1);

        Sample cur=new Sample(now,
                s.primaryActive?s.primaryUsed:Double.NaN,
                s.secondaryActive?s.secondaryUsed:Double.NaN,
                s.primaryConfirmed,
                s.primaryResetMs,
                s.secondaryResetMs,
                s.resetAvailableCount);

        // Once paired, accepted records are immutable. Never replace an
        // imported row (or a potentially already uploaded local row).
        if(!DeviceSync.enabled(c)&&prev!=null&&!prev.syncOrigin&&now-prev.at<30_000L){
            samples.set(samples.size()-1,cur);
            prev=samples.size()>=2?samples.get(samples.size()-2):null;
        }else{
            samples.add(cur);
        }
        pruneSamples(c,samples,now);
        saveSamples(c,samples);
        localChanged(c);

        if(prev!=null)detectTransitions(c,prev,cur);
    }

    static synchronized void addEvent(Context c,String type,String label,String source){
        List<Event> events=loadEvents(c);
        long now=System.currentTimeMillis();
        if(!events.isEmpty()){
            Event last=events.get(events.size()-1);
            if(Math.abs(now-last.at)<120_000L && last.type.equals(type) && last.label.equals(label))return;
        }
        events.add(new Event(now,type,label,source==null?"":source));
        long min=now-retentionMs(c);
        events.removeIf(e->e.at<min);
        saveEvents(c,events);
        localChanged(c);
    }

    private static synchronized void publicResetEvent(Context c,long at){
        if(at<=0||at>System.currentTimeMillis()||at<System.currentTimeMillis()-retentionMs(c))return;
        final String label="Global Reset（公開紀錄時間 · codex-reset.com）";
        List<Event> events=loadEvents(c);
        for(Event e:events)if(e.at==at&&"global_reset".equals(e.type)&&label.equals(e.label))return;
        events.add(new Event(at,"global_reset",label,"codex-reset.com"));
        events.sort(Comparator.comparingLong(e->e.at));
        events.removeIf(e->e.at<System.currentTimeMillis()-retentionMs(c));
        saveEvents(c,events);localChanged(c);
    }
    static Object portableGlobal(Context c)throws Exception{
        GlobalResetStats g=loadGlobalResetStats(c);
        if(g==null||g.lastResetAt<=0)return JSONObject.NULL;
        return new JSONObject().put("last_reset_at",Instant.ofEpochMilli(g.lastResetAt).toString())
            .put("age_days",JSONObject.NULL).put("avg_days",g.avgDays)
            .put("median_days",g.medianDays).put("p24",JSONObject.NULL).put("p48",JSONObject.NULL)
            .put("median_estimate_at",JSONObject.NULL)
            .put("forecast_checked_at",g.forecastCheckedAt).put("announced_deadline_at",g.announcedDeadlineAt).put("announcement_post_at",g.announcementPostAt)
            .put("timeline_checked_at",g.timelineCheckedAt).put("verified_reset_times",g.verifiedResetTimes);
    }
    static void applyPortableGlobal(Context c,JSONObject remote)throws Exception{
        if(remote==null)return;
        long at=CreditSyncState.stamp(remote.optString("last_reset_at",""));
        GlobalResetStats current=loadGlobalResetStats(c);
        if(at<=0||at>System.currentTimeMillis()||(current!=null&&current.lastResetAt>at))return;
        JSONObject value=new JSONObject().put("last",at)
            .put("age",(System.currentTimeMillis()-at)/86400_000d)
            .put("avg",remote.optDouble("avg_days",0)).put("median",remote.optDouble("median_days",0))
            .put("p24",-1).put("p48",-1).put("estimate",0);
        mergeForecast(value,remote,current,at);
        mergeTimeline(value,remote,current);
        prefs(c).edit().putString(KEY_GLOBAL_STATS,value.toString()).apply();
        publicResetEvent(c,at);
    }

    static GlobalResetStats loadGlobalResetStats(Context c){
        try{
            String raw=prefs(c).getString(KEY_GLOBAL_STATS,"");
            if(raw==null||raw.isEmpty())return null;
            JSONObject o=new JSONObject(raw);
            return new GlobalResetStats(
                    o.optLong("last",0),
                    o.optDouble("age",0),
                    o.optDouble("avg",0),
                    o.optDouble("median",0),
                    o.optInt("p24",-1),
                    o.optInt("p48",-1),
                    o.optLong("estimate",0),o.optString("forecast_checked_at",""),o.optString("announced_deadline_at",""),o.optString("announcement_post_at",""),o.optString("timeline_checked_at",""),o.optJSONArray("verified_reset_times"));
        }catch(Exception e){
            return null;
        }
    }

    // Forecast metadata is independent from the observed reset time.
    // Keep a newer observation when an old or offline peer syncs.
    private static void mergeForecast(JSONObject value,JSONObject remote,GlobalResetStats current,long last)throws Exception{
        String checked=remote.optString("forecast_checked_at","");
        String deadline=remote.optString("announced_deadline_at","");
        String post=remote.optString("announcement_post_at","");
        if(current!=null&&CreditSyncState.stamp(current.forecastCheckedAt)>CreditSyncState.stamp(checked)){
            checked=current.forecastCheckedAt;deadline=current.announcedDeadlineAt;post=current.announcementPostAt;
        }
        if(CreditSyncState.stamp(post)<=last){deadline="";post="";}
        value.put("forecast_checked_at",checked).put("announced_deadline_at",deadline).put("announcement_post_at",post);
    }

    private static void mergeTimeline(JSONObject value,JSONObject remote,GlobalResetStats current)throws Exception{
        JSONArray times=remote.optJSONArray("verified_reset_times");
        String checked=remote.optString("timeline_checked_at","");
        if(current!=null&&(times==null||times.length()==0||CreditSyncState.stamp(current.timelineCheckedAt)>CreditSyncState.stamp(checked))){
            times=current.verifiedResetTimes;checked=current.timelineCheckedAt;
        }
        // Old peers need not know about this calendar, and cannot erase it.
        if(times!=null)value.put("verified_reset_times",times);
        value.put("timeline_checked_at",checked);
    }

    private static JSONObject globalForecast(JSONObject forecast,long last,long now)throws Exception{
        JSONObject out=new JSONObject();
        String checked=forecast.optString("updated_at","");
        long checkedMs=CreditSyncState.stamp(checked);
        if(checkedMs<=0||checkedMs>now+60_000L)return out;
        out.put("forecast_checked_at",checked);
        JSONObject signal=forecast.optJSONObject("official_signal"),outlook=forecast.optJSONObject("reset_outlook"),alert=forecast.optJSONObject("latest_alert");
        if(signal==null||outlook==null||alert==null)return out;
        JSONObject display=outlook.optJSONObject("display_signal"),window=signal.optJSONObject("window");
        if(display==null)return out;
        String id=signal.optString("tweet_id",""),post=signal.optString("at","");
        long posted=CreditSyncState.stamp(post);
        if(!"announced".equals(forecast.optString("mode"))||!"global".equals(display.optString("reset_type"))
          ||!id.matches("[0-9]+")||!id.equals(display.optString("tweet_id"))
          ||!"active".equals(alert.optString("state"))||!id.equals(alert.optString("id"))||posted<=last||posted>now)return out;
        String target="";
        if("dated_commitment".equals(signal.optString("signal_type"))&&window!=null&&"deadline".equals(window.optString("target_kind"))
          &&window.optString("target_at","").equals(window.optString("end_at","")))target=window.optString("target_at","");
        else if("promise".equals(signal.optString("signal_type"))&&window==null)
            target=GlobalAnnouncement.explicitPacificDeadline(signal.optString("summary",""),post);
        long deadline=CreditSyncState.stamp(target);
        // Active overdue commitments are retained until the source confirms or
        // supersedes them, but never treated as proof of an actual reset.
        if(deadline>posted)out.put("announced_deadline_at",target).put("announcement_post_at",post);
        return out;
    }

    static void refreshGlobalResetStats(Context c,boolean force){
        long now=System.currentTimeMillis();
        long lastCheck=prefs(c).getLong(KEY_GLOBAL_STATS_AT,0);
        GlobalResetStats current=loadGlobalResetStats(c);
        long deadline=current==null?0:CreditSyncState.stamp(current.announcedDeadlineAt);
        if(!force&&now-lastCheck<GlobalAnnouncement.pollIntervalMs(deadline,now))return;
        try{
            CodexClient cli=new CodexClient(c);
            long lastReset=0;
            String timelineRaw=cli.getPublicJson(
                    RESET_API,
                    "CodexCredits/2.0.12 (+https://github.com/ChrisTorng/CodexCredits)");
            JSONObject timeline=new JSONObject(timelineRaw);
            JSONArray arr=timeline.optJSONArray("events");
            List<Long> resets=new ArrayList<>();
            if(arr!=null){
                for(int i=0;i<arr.length();i++){
                    JSONObject o=arr.optJSONObject(i);
                    if(o==null)continue;
                    if(!"reset".equalsIgnoreCase(o.optString("group","")))continue;
                    if(!"announced".equalsIgnoreCase(o.optString("announcement_state","")))continue;
                    if(!o.optBoolean("confirmed",false))continue;
                    if(!"reset_observed".equals(o.optString("observation_result",""))&&
                       !("archive".equals(o.optString("source",""))&&"high".equals(o.optString("confidence",""))))continue;
                    String ts=o.optString("effective_at","");
                    if(ts.isEmpty())ts=o.optString("observed_at","");
                    if(ts.isEmpty())ts=o.optString("announced_at","");
                    if(ts.isEmpty())continue;
                    try{resets.add(Instant.parse(ts).toEpochMilli());}catch(Exception ignored){}
                }
            }
            resets=new ArrayList<>(new java.util.TreeSet<>(resets));
            resets.removeIf(t->t>now);
            if(resets.isEmpty())return;
            lastReset=resets.get(resets.size()-1);
            for(long at:resets)publicResetEvent(c,at);
            double age=(now-lastReset)/(24d*60*60_000d);

            List<Double> gaps=new ArrayList<>();
            // Use recent verified resets only so the estimate adapts to current cadence.
            int start=Math.max(1,resets.size()-10);
            for(int i=start;i<resets.size();i++){
                long gap=resets.get(i)-resets.get(i-1);
                if(gap>0)gaps.add(gap/(24d*60*60_000d));
            }
            double avg=0,median=0;
            if(!gaps.isEmpty()){
                for(double g:gaps)avg+=g;
                avg/=gaps.size();
                gaps.sort(Double::compareTo);
                int n=gaps.size();
                median=n%2==1?gaps.get(n/2):(gaps.get(n/2-1)+gaps.get(n/2))/2d;
            }


            JSONObject out=new JSONObject()
                    .put("last",lastReset)
                    .put("age",age)
                    .put("avg",avg)
                    .put("median",median)
                    .put("p24",-1)
                    .put("p48",-1)
                    .put("estimate",0);
            JSONObject forecast=new JSONObject();
            try{forecast=globalForecast(new JSONObject(cli.getPublicJson(FORECAST_API,"CodexCredits/2.0.40")),lastReset, System.currentTimeMillis());}catch(Exception ignored){}
            GlobalResetStats prior=loadGlobalResetStats(c);
            mergeForecast(out, forecast, prior,lastReset);
            JSONArray times=new JSONArray();
            for(long at:resets)times.put(Instant.ofEpochMilli(at).toString());
            JSONObject calendar=new JSONObject().put("timeline_checked_at",timeline.optString("updated_at","")).put("verified_reset_times",times);
            mergeTimeline(out,calendar,prior);
            prefs(c).edit()
                    .putString(KEY_GLOBAL_STATS,out.toString())
                    .putLong(KEY_GLOBAL_STATS_AT,now)
                    .apply();
        }catch(Exception ignored){
            prefs(c).edit().putLong(KEY_GLOBAL_STATS_AT,now).apply();
        }
    }

    static List<Sample> loadSamples(Context c){
        List<Sample> out=new ArrayList<>();
        String raw=prefs(c).getString(KEY_SAMPLES,"[]");
        try{
            JSONArray a=new JSONArray(raw);
            for(int i=0;i<a.length();i++){
                JSONObject o=a.optJSONObject(i);
                if(o==null)continue;
                out.add(new Sample(
                        o.optLong("at",0),
                        o.optDouble("p",Double.NaN),
                        o.optDouble("w",Double.NaN),
                        o.optBoolean("pc",false),
                        o.optLong("pr",0),
                        o.optLong("wr",0),
                        o.optInt("b",-1),
                        o.optBoolean("sync_origin",false)));
            }
        }catch(Exception ignored){}
        out.sort(Comparator.comparingLong(s->s.at));
        return out;
    }

    static List<Event> loadEvents(Context c){
        List<Event> out=new ArrayList<>();
        String raw=prefs(c).getString(KEY_EVENTS,"[]");
        try{
            JSONArray a=new JSONArray(raw);
            for(int i=0;i<a.length();i++){
                JSONObject o=a.optJSONObject(i);
                if(o==null)continue;
                out.add(new Event(
                        o.optLong("at",0),
                        o.optString("type","event"),
                        o.optString("label",""),
                        o.optString("source",""),
                        o.optBoolean("sync_origin",false)));
            }
        }catch(Exception ignored){}
        out.sort(Comparator.comparingLong(e->e.at));
        return out;
    }

    static synchronized int mergeSync(Context c,List<JSONObject> rows)throws Exception{
        return mergeHistory(c,rows,true,0);
    }
    // Import previously retained local SQLite samples as local observations;
    // only the current account's known time interval is eligible for upload.
    static synchronized int mergeLocalSync(Context c,List<JSONObject> rows,long since)throws Exception{
        return mergeHistory(c,rows,false,since);
    }
    private static int mergeHistory(Context c,List<JSONObject> rows,boolean remote,long since)throws Exception{
        List<Sample> samples=loadSamples(c); List<Event> events=loadEvents(c);
        java.util.Set<Long> sampleIds=new java.util.HashSet<>();
        for(Sample sample:samples)sampleIds.add(sample.at);
        java.util.Set<String> eventIds=new java.util.HashSet<>();
        for(Event event:events)eventIds.add(event.at+"\0"+event.type+"\0"+event.label+"\0"+event.source);
        int added=0;
        final long now=System.currentTimeMillis(),minimum=Math.max(since,now-retentionMs(c));
        for(JSONObject row:rows){
            long at=row.getLong("at");
            if(at<minimum||at>now+300_000L)continue;
            if("sample".equals(row.getString("type"))){
                if(sampleIds.add(at)){
                    samples.add(new Sample(at,row.optDouble("primaryUsed",Double.NaN),row.optDouble("weeklyUsed",Double.NaN),
                        row.optBoolean("primaryConfirmed",false),row.optLong("primaryReset",0)*1000L,row.optLong("weeklyReset",0)*1000L,row.optInt("bankedCount",-1),remote));
                    added++;
                }
            }else if(remote&&"event".equals(row.getString("type"))){
                String type=row.getString("eventType"),label=row.getString("label"),source=row.getString("source");
                if(CreditSyncState.RECORD.equals(type))continue;
                if(eventIds.add(at+"\0"+type+"\0"+label+"\0"+source)){events.add(new Event(at,type,label,source,true));added++;}
            }
        }
        if(added==0)return 0;
        samples.sort(Comparator.comparingLong(x->x.at));events.sort(Comparator.comparingLong(x->x.at));
        pruneSamples(c,samples,now);events.removeIf(e->e.at<now-retentionMs(c));
        // Native history must be durable BEFORE the relay cursor advances.
        // A crash between saving history and advancing the cursor replays
        // immutable ids harmlessly instead of losing downloaded records.
        SharedPreferences.Editor edit=prefs(c).edit()
            .putString(KEY_SAMPLES,samplesJson(samples).toString())
            .putString(KEY_EVENTS,eventsJson(events).toString());
        if(!remote)edit.putLong(KEY_LOCAL_REVISION,localRevision(c)+1);
        if(!edit.commit())throw new IllegalStateException("同步歷程儲存失敗");
        return added;
    }

    private static void detectTransitions(Context c,Sample prev,Sample cur){
        boolean bankedDown=prev.bankedCount>=0&&cur.bankedCount>=0&&cur.bankedCount<prev.bankedCount;
        boolean weeklyDropped=cur.weeklyUsed+2.0<prev.weeklyUsed;
        boolean primaryDropped=cur.primaryUsed+2.0<prev.primaryUsed;
        boolean weeklyResetShift=Math.abs(cur.weeklyReset-prev.weeklyReset)>60*60_000L &&
                cur.weeklyReset>0 && prev.weeklyReset>0;

        if(prev.bankedCount>=0&&cur.bankedCount>prev.bankedCount){
            addEvent(c,"banked_grant",
                    "Banked Reset +"+(cur.bankedCount-prev.bankedCount),
                    "OpenAI account");
        }

        if(bankedDown && (weeklyDropped||primaryDropped||weeklyResetShift)){
            addEvent(c,"banked_reset",
                    "推測已使用 Banked Reset（可用次數下降）",
                    "OpenAI account");
            return;
        }

        boolean naturalWeekly=prev.weeklyReset>0 &&
                cur.at>=prev.weeklyReset-15*60_000L &&
                cur.at<=prev.weeklyReset+60*60_000L;

        if(weeklyDropped && !naturalWeekly){
            Event confirmed=findRecentPublicGlobalReset(c,cur.at);
            if(confirmed!=null){
                publicResetEvent(c,confirmed.at);
            }else{
                addEvent(c,"unexpected_reset",
                        "疑似外部／未確認 Reset（週用量不預期下降）",
                        "本機推論");
            }
        }else if(naturalWeekly && weeklyDropped){
            addEvent(c,"weekly_reset","週用量自然重置","OpenAI quota");
        }
    }

    private static Event findRecentPublicGlobalReset(Context c,long around){
        try{
            String raw=new CodexClient(c).getPublicJson(
                    RESET_API,
                    "CodexCredits/2.0.12 (+https://github.com/ChrisTorng/CodexCredits)");
            JSONObject root=new JSONObject(raw);
            JSONArray events=root.optJSONArray("events");
            if(events==null)return null;

            long bestDiff=Long.MAX_VALUE;
            Event best=null;
            for(int i=0;i<events.length();i++){
                JSONObject o=events.optJSONObject(i);
                if(o==null)continue;
                if(!"reset".equalsIgnoreCase(o.optString("group","")))continue;

                String state=o.optString("announcement_state","");
                if(!"announced".equalsIgnoreCase(state))continue;
                // The public timeline frequently confirms real resets as
                // operator-observed/medium, not just archive/high. Accept actual
                // observed resets, but never preliminary announcements.
                boolean observed="reset_observed".equalsIgnoreCase(
                        o.optString("observation_result",""));
                boolean archived="archive".equalsIgnoreCase(o.optString("source","")) &&
                        "high".equalsIgnoreCase(o.optString("confidence",""));
                if(!o.optBoolean("confirmed",false) || !(observed||archived))continue;

                String ts=o.optString("effective_at","");
                if(ts.isEmpty()||"null".equals(ts))ts=o.optString("observed_at","");
                if(ts.isEmpty()||"null".equals(ts))ts=o.optString("announced_at","");
                if(ts.isEmpty())continue;

                long at=Instant.parse(ts).toEpochMilli();
                long delay=around-at;
                // Local sampling commonly discovers the reset 10-15m afterward.
                // Permit slight announcement lag and bounded propagation time.
                if(delay>=-15L*60_000L && delay<=3L*60*60_000L &&
                        Math.abs(delay)<bestDiff){
                    bestDiff=Math.abs(delay);
                    best=new Event(at,"global_reset",
                            "Global Reset（公開紀錄確認）",
                            "codex-reset.com");
                }
            }
            return best;
        }catch(Exception ignored){
            return null;
        }
    }

    private static void pruneSamples(Context c,List<Sample> samples,long now){
        // Retention is time-based, not a fixed number of records: two
        // devices may produce many more samples than one.
        long min=now-retentionMs(c);
        samples.removeIf(s->s.at<min);
    }

    private static JSONArray samplesJson(List<Sample> samples){
        JSONArray a=new JSONArray();
        for(Sample s:samples){
            try{
                a.put(new JSONObject()
                        .put("at",s.at)
                        .put("p",Double.isFinite(s.primaryUsed)?s.primaryUsed:JSONObject.NULL)
                        .put("w",Double.isFinite(s.weeklyUsed)?s.weeklyUsed:JSONObject.NULL)
                        .put("pc",s.primaryConfirmed)
                        .put("pr",s.primaryReset)
                        .put("wr",s.weeklyReset)
                        .put("b",s.bankedCount<0?JSONObject.NULL:s.bankedCount)
                        .put("sync_origin",s.syncOrigin));
            }catch(Exception ignored){}
        }
        return a;
    }
    private static void saveSamples(Context c,List<Sample> samples){
        prefs(c).edit().putString(KEY_SAMPLES,samplesJson(samples).toString()).apply();
    }

    private static JSONArray eventsJson(List<Event> events){
        JSONArray a=new JSONArray();
        for(Event e:events){
            try{
                a.put(new JSONObject()
                        .put("at",e.at)
                        .put("type",e.type)
                        .put("label",e.label)
                        .put("source",e.source)
                        .put("sync_origin",e.syncOrigin));
            }catch(Exception ignored){}
        }
        return a;
    }
    private static void saveEvents(Context c,List<Event> events){
        prefs(c).edit().putString(KEY_EVENTS,eventsJson(events).toString()).apply();
    }

    private static SharedPreferences prefs(Context c){
        return Scheduler.prefs(c);
    }
}
