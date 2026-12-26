package com.christorng.androidcodextools;

import org.json.JSONArray;
import org.json.JSONObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Coupon state is versioned independently of sampled quota. This merge is
 * equivalent to Rust Credits::merged; a confirmed terminal ID is monotonic. */
final class CreditSyncState {
    static final String RECORD="banked_credit_state";
    private CreditSyncState(){}
    static long stamp(String s){
        try{return Instant.parse(s).toEpochMilli();}catch(Exception e){return 0;}
    }
    static long observed(JSONObject s){return s==null?0:stamp(s.optString("checked_at",""));}
    static String time(long at){return Instant.ofEpochMilli(at).toString();}
    static JSONArray array(JSONObject s,String k){JSONArray a=s==null?null:s.optJSONArray(k);return a==null?new JSONArray():a;}
    private static List<JSONObject> rows(JSONObject s,String k){
        List<JSONObject> out=new ArrayList<>();
        JSONArray a=array(s,k);
        for(int i=0;i<a.length();i++){JSONObject x=a.optJSONObject(i);if(x!=null)out.add(x);}
        return out;
    }
    private static JSONObject tombstone(JSONObject credit,String at,String kind,String source)throws Exception{
        return new JSONObject().put("id",credit.getString("id")).put("expires_at",credit.optString("expires_at",""))
            .put("at",at).put("kind",kind).put("source",source);
    }
    static JSONObject official(CodexClient.ResetCredits credits,long checkedAt)throws Exception{
        JSONArray available=new JSONArray();
        for(CodexClient.ResetCredit item:credits.available)available.put(new JSONObject()
            .put("id",item.id).put("title",item.title==null?"":item.title)
            .put("description",item.description==null?"":item.description)
            .put("expires_at",item.expiresAt==null?"":item.expiresAt));
        return new JSONObject().put("count",credits.availableCount).put("available",available)
            .put("checked_at",time(checkedAt)).put("retired",new JSONArray());
    }
    static JSONObject merge(JSONObject old,JSONObject incoming,long now)throws Exception{
        if(incoming==null)return old;
        if(incoming.optJSONArray("available")==null)throw new IllegalArgumentException("invalid credit state");
        long oldAt=observed(old),newAt=observed(incoming);
        boolean newer=newAt>0&&newAt>=oldAt&&newAt<=now+300_000L;
        JSONObject base=old==null||newer?incoming:old;
        JSONObject result=new JSONObject(base.toString());
        Map<String,JSONObject> retired=new TreeMap<>();
        List<JSONObject> terminal=rows(old,"retired");
        terminal.addAll(rows(incoming,"retired"));
        for(JSONObject r:terminal){
            String id=r.optString("id",""),kind=r.optString("kind","");
            long at=stamp(r.optString("at","")),expiry=stamp(r.optString("expires_at",""));
            if(id.isEmpty()||!("used".equals(kind)||"expired".equals(kind))||at<=0||at>now+300_000L||now-Math.max(at,expiry)>30L*86400_000L)continue;
            JSONObject previous=retired.get(id);
            if(previous!=null){
                String previousKind=previous.optString("kind");
                long prevAt=stamp(previous.optString("at"));
                if("used".equals(previousKind)&&(!"used".equals(kind)||prevAt<=at))continue;
                if(previousKind.equals(kind)&&prevAt<=at)continue;
            }
            retired.put(id,r);
        }
        if(newer)for(JSONObject credit:rows(old,"available")){
            String id=credit.optString("id","");
            long expiry=stamp(credit.optString("expires_at",""));
            if(!id.isEmpty()&&expiry>0&&expiry<=newAt&&!retired.containsKey(id))
                retired.put(id,tombstone(credit,credit.getString("expires_at"),"expired","OpenAI deadline (last observed available)"));
        }
        List<JSONObject> available=rows(base,"available");
        for(JSONObject credit:available){
            String id=credit.optString("id","");
            long expiry=stamp(credit.optString("expires_at",""));
            if(!id.isEmpty()&&expiry>0&&expiry<=now&&!retired.containsKey(id))
                retired.put(id,tombstone(credit,credit.getString("expires_at"),"expired","OpenAI deadline (last observed available)"));
        }
        available.removeIf(c->retired.containsKey(c.optString("id")));
        available.sort(Comparator.comparingLong((JSONObject c)->stamp(c.optString("expires_at",""))).thenComparing(c->c.optString("id")));
        JSONArray list=new JSONArray(), removed=new JSONArray();
        for(JSONObject c:available)list.put(c);
        for(JSONObject r:retired.values())removed.put(r);
        return result.put("available",list).put("count",list.length()).put("retired",removed);
    }
    static JSONObject used(JSONObject old,CodexClient.ResetCredit credit,long at)throws Exception{
        JSONObject next=old==null?new JSONObject().put("available",new JSONArray()).put("count",0):new JSONObject(old.toString());
        JSONArray retired=array(next,"retired");
        retired.put(tombstone(new JSONObject().put("id",credit.id).put("expires_at",credit.expiresAt),time(at),"used","android"));
        next.put("checked_at",time(at)).put("retired",retired);
        return merge(old,next,at);
    }
    static JSONObject record(JSONObject credits)throws Exception{
        if(credits==null)return null;
        JSONObject compact=new JSONObject(credits.toString());
        for(JSONObject c:rows(compact,"available"))c.put("description","");
        long at=observed(credits);
        for(JSONObject r:rows(credits,"retired"))at=Math.max(at,stamp(r.optString("at","")));
        if(at<=0)return null;
        JSONObject out=new JSONObject().put("type","event").put("at",at).put("eventType",RECORD)
            .put("label","Banked Reset 狀態更新").put("source","android").put("credits",compact);
        return out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=2950?out:null;
    }
}
