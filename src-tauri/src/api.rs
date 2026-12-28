use serde::{Deserialize,Serialize};
use serde_json::Value;
#[cfg(target_os="android")]
fn native_json<T:serde::de::DeserializeOwned>(raw:&str,service:&str)->Result<T,String>{
 let value:Value=serde_json::from_str(raw).map_err(|e|format!("{service} 回應格式錯誤: {e}"))?;
 if let Some(error)=value["error"].as_str(){return Err(format!("{service}: {error}"));}
 serde_json::from_value(value).map_err(|e|format!("{service} 資料不完整: {e}"))
}
const USAGE_URL:&str="https://chatgpt.com/backend-api/wham/usage";
const RESET_URL:&str="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits";
const CONSUME_URL:&str="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";
#[derive(Debug,Clone,Serialize,Deserialize,Default)]
pub struct Usage {
 pub five_hour:Option<f64>, pub weekly:Option<f64>, pub five_reset:Option<String>,
 pub weekly_reset:Option<String>,pub plan:String,pub allowed:bool,pub limit_reached:bool,
 pub primary_confirmed:bool,pub checked_at:String,
}
/** Server-side guard for OpenAI banked reset redemption.
 * The API stores used_percent; <80% remaining means >20% used.
 */
pub fn banked_reset_eligible(usage:&Usage)->bool{
 let covered_five=!usage.plan.to_ascii_lowercase().starts_with("pro");
 let qualifies=|used:Option<f64>|used.is_some_and(|v|v.is_finite()&&v>20.&&v<=100.);
 (covered_five&&qualifies(usage.five_hour))||qualifies(usage.weekly)
}
#[derive(Debug,Clone,Serialize,Deserialize,Default,PartialEq)]
pub struct Credit {pub id:String,pub title:String,pub description:String,pub expires_at:String}
#[derive(Debug,Clone,Serialize,Deserialize,Default,PartialEq)]
pub struct RetiredCredit {
 pub id:String,pub expires_at:String,pub at:String,pub kind:String,pub source:String,
}
#[derive(Debug,Clone,Serialize,Deserialize,Default,PartialEq)]
pub struct Credits {
 pub count:i64,pub available:Vec<Credit>,
 #[serde(default)] pub checked_at:Option<String>,
 #[serde(default)] pub retired:Vec<RetiredCredit>,
}
pub fn stamp(value:&str)->i64{
 chrono::DateTime::parse_from_rfc3339(value).ok().map(|d|d.timestamp_millis()).unwrap_or(0)
}
impl Credits{
 pub fn observed_at(&self)->i64{self.checked_at.as_deref().map(stamp).unwrap_or(0)}
 /// Credits are independent of quota sampling. A missing/stale peer timestamp
 /// cannot overwrite a newer official observation. Union confirmed terminal
 /// IDs even when a report's list is older; never resurrect a used credit.
 pub fn merged(old:Option<&Self>,incoming:&Self,now_ms:i64)->Self{
  let old_at=old.map(Self::observed_at).unwrap_or(0);
  let new_at=incoming.observed_at();
  let newer=new_at>0&&new_at>=old_at&&new_at<=now_ms+300_000;
  let mut result=if old.is_none()||newer{incoming.clone()}else{old.unwrap().clone()};
  let mut retired=std::collections::BTreeMap::<String,RetiredCredit>::new();
  for r in old.into_iter().flat_map(|c|c.retired.iter()).chain(incoming.retired.iter()){
   let at=stamp(&r.at);let expiry=stamp(&r.expires_at);
   if r.id.is_empty()||!matches!(r.kind.as_str(),"used"|"expired")||at<=0||at>now_ms+300_000||now_ms-at.max(expiry)>30*86400_000{continue}
   match retired.get(&r.id){
    Some(prev) if prev.kind=="used"&&(r.kind!="used"||stamp(&prev.at)<=at)=>{},
    Some(prev) if prev.kind==r.kind&&stamp(&prev.at)<=at=>{},
    _=>{retired.insert(r.id.clone(),r.clone());}
   }
  }
  // The exact deadline is known, but meeting it without a confirmed use is
  // only last-known expiry evidence. Never infer consumption from absence.
  if newer{
   if let Some(prev)=old{
    for credit in &prev.available{
     let expiry=stamp(&credit.expires_at);
     if expiry>0&&expiry<=new_at&&!retired.contains_key(&credit.id){
      retired.insert(credit.id.clone(),RetiredCredit{id:credit.id.clone(),expires_at:credit.expires_at.clone(),
       at:credit.expires_at.clone(),kind:"expired".into(),source:"OpenAI deadline (last observed available)".into()});
     }
    }
   }
  }
  for credit in &result.available{
   let expiry=stamp(&credit.expires_at);
   if expiry>0&&expiry<=now_ms&&!retired.contains_key(&credit.id){
    retired.insert(credit.id.clone(),RetiredCredit{id:credit.id.clone(),expires_at:credit.expires_at.clone(),
     at:credit.expires_at.clone(),kind:"expired".into(),source:"OpenAI deadline (last observed available)".into()});
   }
  }
  result.available.retain(|c|!retired.contains_key(&c.id));
  result.available.sort_by(|a,b|stamp(&a.expires_at).cmp(&stamp(&b.expires_at)).then(a.id.cmp(&b.id)));
  result.count=result.available.len() as i64;
  result.retired=retired.into_values().collect();
  result
 }
 pub fn confirmed_used(&self,credit:&Credit,at:&str,source:&str)->Self{
  let mut next=self.clone();
  next.checked_at=Some(at.to_owned());
  next.retired.push(RetiredCredit{id:credit.id.clone(),expires_at:credit.expires_at.clone(),at:at.into(),kind:"used".into(),source:source.into()});
  Self::merged(Some(self),&next,stamp(at))
 }
 // Only logical list/lifecycle changes require an independent relay record;
 // the leader's periodic snapshot carries ordinary observation timestamps.
 pub fn changed(&self,old:Option<&Self>)->bool{
  old.is_none_or(|old|old.observed_at()==0||old.available!=self.available||old.retired!=self.retired)
 }
}
#[derive(Debug,Clone,Serialize,Deserialize,Default)]
pub struct Global {pub last_reset_at:Option<String>,pub age_days:Option<f64>,pub p24:Option<i64>,pub p48:Option<i64>,pub avg_days:Option<f64>,pub median_days:Option<f64>,pub median_estimate_at:Option<String>,
 #[serde(default)] pub forecast_checked_at:Option<String>,
 #[serde(default)] pub announced_deadline_at:Option<String>,
 #[serde(default)] pub announcement_post_at:Option<String>,
 #[serde(default)] pub timeline_checked_at:Option<String>,
 #[serde(default)] pub verified_reset_times:Vec<String>}
fn bucket(root:&Value,name:&str)->(Option<f64>,Option<String>){
 let b=&root[name];
 let pct=b["used_percent"].as_f64().filter(|n|n.is_finite()).map(|n|n.clamp(0.,100.));
 let reset=b["reset_at"].as_str().map(str::to_owned)
  .or_else(||b["reset_at"].as_i64().and_then(|n|chrono::DateTime::from_timestamp(n,0).map(|t|t.to_rfc3339())));
 (pct,reset)
}
fn http()->Result<reqwest::Client,String>{reqwest::Client::builder().timeout(std::time::Duration::from_secs(25)).build().map_err(|e|e.to_string())}
fn authorized(client:&reqwest::Client,url:&str,token:&str,account:Option<&str>)->reqwest::RequestBuilder{
 let mut r=client.get(url).bearer_auth(token).header("User-Agent","CodexCredits/0.2");
 if let Some(id)=account {r=r.header("ChatGPT-Account-Id",id);}
 r
}
pub async fn fetch_usage(token:&str,account_id:Option<&str>)->Result<Usage,String>{
 #[cfg(target_os="android")]
 {
  let _=(token,account_id);
  let raw=tokio::task::spawn_blocking(crate::android_bridge::native_usage)
   .await.map_err(|e|format!("Android 用量工作失敗: {e}"))??;
  return native_json(&raw,"Android 用量查詢");
 }
 #[cfg(not(target_os="android"))]
 {

 let client=http()?;
 let response=authorized(&client,USAGE_URL,token,account_id).send().await.map_err(|e|e.to_string())?;
 if !response.status().is_success(){return Err(format!("用量查詢 HTTP {}",response.status()));}
 let json:Value=response.json().await.map_err(|e|e.to_string())?;
 let limits=&json["rate_limit"];
 let (five_hour,five_reset)=bucket(limits,"primary_window");
 let (weekly,weekly_reset)=bucket(limits,"secondary_window");
 Ok(Usage{five_hour,weekly,five_reset,weekly_reset,
  plan:json["plan_type"].as_str().unwrap_or("—").to_owned(),
  allowed:limits["allowed"].as_bool().unwrap_or(true),
  limit_reached:limits["limit_reached"].as_bool().unwrap_or(false),
  primary_confirmed:false,
  checked_at:chrono::Utc::now().to_rfc3339()})
 }
}
pub async fn fetch_credits(token:&str,account_id:Option<&str>)->Result<Credits,String>{
 #[cfg(target_os="android")]
 {
  let _=(token,account_id);
  let raw=tokio::task::spawn_blocking(crate::android_bridge::native_credits)
   .await.map_err(|e|format!("Android Banked Reset 工作失敗: {e}"))??;
  return native_json(&raw,"Android Banked Reset 查詢");
 }
 #[cfg(not(target_os="android"))]
 {

 let checked_at=chrono::Utc::now().to_rfc3339();
 let client=http()?;
 let response=authorized(&client,RESET_URL,token,account_id).send().await.map_err(|e|e.to_string())?;
 if !response.status().is_success(){return Err(format!("Banked Reset HTTP {}",response.status()));}
 let json:Value=response.json().await.map_err(|e|e.to_string())?;
 let available:Vec<Credit>=json["credits"].as_array().into_iter().flatten()
  .filter(|v|v["status"].as_str().is_some_and(|s|s.eq_ignore_ascii_case("available")))
  .filter_map(|v|Some(Credit{
    id:v["id"].as_str()?.to_string(),title:v["title"].as_str().unwrap_or("Full reset").into(),
    description:v["description"].as_str().unwrap_or("").into(),
    expires_at:v["expires_at"].as_str().unwrap_or("").into()
  })).collect();
 Ok(Credits{count:json["available_count"].as_i64().unwrap_or(available.len() as i64),available,checked_at:Some(checked_at),retired:Vec::new()})
 }
}
pub async fn consume_credit(token:&str,account_id:Option<&str>,credit_id:&str)->Result<i64,String>{
 let client=http()?;
 let mut req=client.post(CONSUME_URL).bearer_auth(token).header("User-Agent","CodexCredits/0.2")
  .json(&serde_json::json!({"redeem_request_id":uuid::Uuid::new_v4().to_string(),"credit_id":credit_id}));
 if let Some(id)=account_id{req=req.header("ChatGPT-Account-Id",id);}
 let response=req.send().await.map_err(|e|e.to_string())?;
 if !response.status().is_success(){return Err(format!("Banked Reset HTTP {}",response.status()));}
 let json:Value=response.json().await.map_err(|e|e.to_string())?;
 Ok(json["windows_reset"].as_i64().unwrap_or(0))
}
/// HTTP 200 is only stream acceptance: the model response may still fail
/// or be cancelled when its SSE body is dropped before response.completed.
fn completed_codex_stream(raw:&str)->Result<(),String>{
 let mut completed=false;
 for line in raw.lines(){
  let Some(payload)=line.trim().strip_prefix("data:")else{continue};
  let Ok(event)=serde_json::from_str::<Value>(payload.trim())else{continue};
  match event["type"].as_str().unwrap_or_default(){
   "response.completed"=>completed=true,
   "response.failed"|"response.incomplete"|"error"=>{
    let detail=event["response"]["error"]["message"].as_str()
     .or_else(||event["error"]["message"].as_str())
     .unwrap_or("Codex 回應未完成");
    return Err(format!("Codex 串流未成功完成：{detail}"));
   },
   _=>{}
  }
 }
 if completed{Ok(())}else{
  Err("Codex 串流已結束但未收到 response.completed；無法確認請求完成".into())
 }
}
pub async fn trigger_minimal(token:&str,account_id:Option<&str>)->Result<(),String>{
 let client=reqwest::Client::builder().timeout(std::time::Duration::from_secs(65)).build().map_err(|e|e.to_string())?;
 let payload=serde_json::json!({"model":"gpt-5.6-luna","store":false,"stream":true,"instructions":"Reply .",
  "input":[{"role":"user","content":[{"type":"input_text","text":"."}]}],
  "reasoning":{"effort":"none"},"text":{"verbosity":"low"}});
 let mut req=client.post("https://chatgpt.com/backend-api/codex/responses")
  .bearer_auth(token).header("User-Agent","CodexCredits/0.2")
  .header("originator","codex-quota-trigger-android").header("OpenAI-Beta","responses=experimental")
  .header("Accept","text/event-stream").json(&payload);
 if let Some(id)=account_id{req=req.header("ChatGPT-Account-Id",id);}
 let response=req.send().await.map_err(|e|e.to_string())?;
 let status=response.status();
 if !status.is_success(){return Err(format!("Codex 請求 HTTP {status}"));}
 // Keep the SSE connection alive until the terminal event. Merely receiving
 // headers then dropping the response can abort an otherwise accepted request.
 let raw=response.text().await.map_err(|e|format!("Codex 串流中斷，完成狀態不明：{e}"))?;
 completed_codex_stream(&raw)
}
// The tracker sometimes marks an explicit official promise as "likely" with
// no structured window. Recover only an unambiguous day + Pacific deadline
// from the actual post, never from model probabilities or historical windows.
fn explicit_pacific_deadline(summary:&str,post:&str)->Option<String>{
 let text=summary.to_ascii_lowercase();
 if !text.contains("reset"){return None}
 let (before,after)=text.split_once("lands by ")?;
 let tomorrow=before.contains("tomorrow");
 let today=before.contains("today");
 if tomorrow==today{return None}
 let deadline=after.split('.').next()?.trim();
 let (clock,zone)=deadline.rsplit_once(' ')?;
 let offset=match zone{"pst"=>-8*3600,"pdt"=>-7*3600,_=>return None};
 let clock=clock.replace(' ',"");
 let (time,pm)=if let Some(t)=clock.strip_suffix("pm"){(t,true)}else{(clock.strip_suffix("am")?,false)};
 let (hour,minute)=if let Some((h,m))=time.split_once(':'){(h.parse::<u32>().ok()?,m.parse::<u32>().ok()?)}else{(time.parse::<u32>().ok()?,0)};
 if !(1..=12).contains(&hour)||minute>=60{return None}
 let tz=chrono::FixedOffset::east_opt(offset)?;
 let posted=chrono::DateTime::parse_from_rfc3339(post).ok()?.with_timezone(&tz);
 let day=if tomorrow{posted.date_naive().succ_opt()?}else{posted.date_naive()};
 let local=day.and_hms_opt(hour%12+if pm{12}else{0},minute,0)?;
 Some(local.and_local_timezone(tz).single()?.with_timezone(&chrono::Utc).to_rfc3339_opts(chrono::SecondsFormat::Secs,true))
}
// Only a dated global commitment, not the site's statistical forecast or a
// banked-reset opportunity. A deadline is not proof that the reset occurred.
fn apply_global_forecast(global:&mut Global,forecast:&Value,now_ms:i64){
 let checked=forecast["updated_at"].as_str().unwrap_or("");
 if stamp(checked)<=0||stamp(checked)>now_ms+60_000{return}
 global.forecast_checked_at=Some(checked.into());
 global.announced_deadline_at=None;global.announcement_post_at=None;
 let signal=&forecast["official_signal"];
 let display=&forecast["reset_outlook"]["display_signal"];
 let window=&signal["window"];
 let post=signal["at"].as_str().unwrap_or("");
 let last=global.last_reset_at.as_deref().map(stamp).unwrap_or(0);
 if forecast["mode"]!="announced"
  ||display["reset_type"]!="global"||display["tweet_id"]!=signal["tweet_id"]
  ||!signal["tweet_id"].as_str().is_some_and(|id|!id.is_empty()&&id.bytes().all(|b|b.is_ascii_digit()))
  ||forecast["latest_alert"]["state"]!="active"
  ||forecast["latest_alert"]["id"]!=signal["tweet_id"]
  ||stamp(post)<=last||stamp(post)>now_ms{return}
 let target=if signal["signal_type"]=="dated_commitment"
  &&window["target_kind"]=="deadline"&&window["target_at"]==window["end_at"]{
  window["target_at"].as_str().map(str::to_owned)
 }else if signal["signal_type"]=="promise"&&window.is_null(){
  signal["summary"].as_str().and_then(|summary|explicit_pacific_deadline(summary,post))
 }else{None};
 if let Some(target)=target.filter(|target|stamp(target)>stamp(post)){
  global.announced_deadline_at=Some(target);global.announcement_post_at=Some(post.into());
 }
}
impl Global{
 pub fn poll_interval_seconds(&self,now_ms:i64)->i64{
  let deadline=self.announced_deadline_at.as_deref().map(stamp).unwrap_or(0);
  if deadline>0&&now_ms>=deadline-3600_000&&now_ms<=deadline+3*3600_000{600}else{3600}
 }
 pub fn merge_forecast(&mut self,old:&Self){
  // The full public calendar is independent of the local usage retention
  // and can be absent in older peers. Only replace it with a newer timeline.
  let before=old.timeline_checked_at.as_deref().map(stamp).unwrap_or(0);
  let after=self.timeline_checked_at.as_deref().map(stamp).unwrap_or(0);
  if self.verified_reset_times.is_empty()||before>after{
   self.timeline_checked_at=old.timeline_checked_at.clone();
   self.verified_reset_times=old.verified_reset_times.clone();
  }

  let before=old.forecast_checked_at.as_deref().map(stamp).unwrap_or(0);
  let after=self.forecast_checked_at.as_deref().map(stamp).unwrap_or(0);
  if before>after{
   self.forecast_checked_at=old.forecast_checked_at.clone();
   self.announced_deadline_at=old.announced_deadline_at.clone();
   self.announcement_post_at=old.announcement_post_at.clone();
  }
  if self.announcement_post_at.as_deref().map(stamp).unwrap_or(0)<=self.last_reset_at.as_deref().map(stamp).unwrap_or(0){
   self.announced_deadline_at=None;self.announcement_post_at=None;
  }
 }
}
pub async fn global_reset()->Result<(Global,Vec<i64>),String>{
 let client=http()?;
 let response=client.get("https://codex-reset.com/api/timeline")
  .header("User-Agent","CodexCredits/0.2").send().await.map_err(|e|e.to_string())?;
 if !response.status().is_success(){return Err(format!("Global Reset HTTP {}",response.status()));}
 let timeline:Value=response.json().await.map_err(|e|e.to_string())?;
 let mut gaps:Vec<f64>=Vec::new();
   // Verified observed global resets are frequently tagged "operator-observed"
   // with medium confidence. "archive/high" alone excludes real resets.
   let mut verified_resets:Vec<i64>=timeline["events"].as_array().into_iter().flatten()
    .filter(|e|e["group"].as_str()==Some("reset")
      && e["announcement_state"].as_str()==Some("announced")
      && e["confirmed"].as_bool()==Some(true)
      && (e["observation_result"].as_str()==Some("reset_observed")
       || (e["source"].as_str()==Some("archive")
        && e["confidence"].as_str()==Some("high"))))
    .filter_map(|e|e["effective_at"].as_str()
       .or_else(||e["observed_at"].as_str())
       .or_else(||e["announced_at"].as_str()))
    .filter_map(|iso|chrono::DateTime::parse_from_rfc3339(iso).ok())
    .map(|t|t.timestamp()).collect();
   verified_resets.sort_unstable();
   verified_resets.dedup();
   verified_resets.retain(|t|*t<=chrono::Utc::now().timestamp());
   let last=verified_resets.last().and_then(|t|chrono::DateTime::from_timestamp(*t,0)).map(|d|d.to_rfc3339());
   if last.is_none(){return Err("Global Reset 尚無經確認的歷史資料".into());}
   let start=verified_resets.len().saturating_sub(10).max(1);
   for i in start..verified_resets.len(){
    let diff=verified_resets[i]-verified_resets[i-1];
    if diff>0{gaps.push(diff as f64/86400.)}
   }
 gaps.sort_by(|a,b|a.total_cmp(b));
 let avg=if gaps.is_empty(){None}else{Some(gaps.iter().sum::<f64>()/gaps.len() as f64)};
 let median=if gaps.is_empty(){None}else{
  let n=gaps.len();Some(if n%2!=0{gaps[n/2]}else{(gaps[n/2-1]+gaps[n/2])/2.})};
 let mut global=Global{last_reset_at:last,avg_days:avg,median_days:median,
  timeline_checked_at:timeline["updated_at"].as_str().filter(|t|stamp(t)>0&&stamp(t)<=chrono::Utc::now().timestamp_millis()+60_000).map(str::to_owned),
  verified_reset_times:verified_resets.iter().filter_map(|t|chrono::DateTime::from_timestamp(*t,0)).map(|d|d.to_rfc3339()).collect(),
  ..Default::default()};
 if let Ok(response)=client.get("https://codex-reset.com/api/forecast").timeout(std::time::Duration::from_secs(8)).header("User-Agent","CodexCredits/0.2").send().await{
  if response.status().is_success(){
   if let Ok(forecast)=response.json::<Value>().await{apply_global_forecast(&mut global,&forecast,chrono::Utc::now().timestamp_millis());}
  }
 }
 Ok((global,verified_resets))
}
pub async fn ntfy_send(topic:&str,title:&str,message:&str)->Result<(),String>{
 let url=url::Url::parse(topic).map_err(|_|"ntfy 網址格式錯誤")?;
 let name=url.path().trim_matches('/');
 if url.scheme()!="https"||url.host_str()!=Some("ntfy.sh")||url.query().is_some()
  ||url.fragment().is_some()||name.is_empty()||name.contains('/')||
  !name.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'-'||b==b'_')
 {return Err("目前僅支援 https://ntfy.sh/<專屬 topic>".into());}
 let response=http()?.post("https://ntfy.sh/").json(&serde_json::json!({
   "topic":name,"title":title,"message":message
 })).send().await.map_err(|e|e.to_string())?;
 if !response.status().is_success(){return Err(format!("ntfy HTTP {}",response.status()));}
 Ok(())
}
#[cfg(test)]mod tests{
 use super::*;
 #[test]fn global_forecast_uses_dated_global_commitment_only(){
  let now=stamp("2026-12-26T05:20:00Z");
  let mut g=Global{last_reset_at:Some("2026-12-25T22:49:12Z".into()),..Default::default()};
  let mut data=serde_json::json!({"mode":"announced","updated_at":"2026-12-26T05:19:00Z",
   "official_signal":{"tweet_id":"123","signal_type":"dated_commitment","at":"2026-12-25T22:49:48Z","window":{"target_kind":"deadline","target_at":"2026-12-27T00:00:00Z","end_at":"2026-12-27T00:00:00Z"}},
   "reset_outlook":{"display_signal":{"tweet_id":"123","reset_type":"global"}},
   "latest_alert":{"state":"active","id":"123"}});
  apply_global_forecast(&mut g,&data,now);
  assert_eq!(g.announced_deadline_at.as_deref(),Some("2026-12-27T00:00:00Z"));
  let mut stale=Global{last_reset_at:g.last_reset_at.clone(),..Default::default()};
  stale.merge_forecast(&g);assert_eq!(stale.announced_deadline_at,g.announced_deadline_at);
  stale.last_reset_at=Some("2026-12-26T03:00:00Z".into());
  stale.merge_forecast(&g);assert!(stale.announced_deadline_at.is_none());
  apply_global_forecast(&mut g,&data,stamp("2026-12-27T00:00:00Z"));assert_eq!(g.announced_deadline_at.as_deref(),Some("2026-12-27T00:00:00Z"));
  data["reset_outlook"]["display_signal"]["reset_type"]=serde_json::json!("banked");
  apply_global_forecast(&mut g,&data,now);assert!(g.announced_deadline_at.is_none());
 }
 #[test]fn explicit_promise_without_window_uses_post_day_in_pacific_time(){
  let now=stamp("2026-12-27T07:12:48Z");
  let mut g=Global{last_reset_at:Some("2026-12-26T22:33:59Z".into()),..Default::default()};
  let mut data=serde_json::json!({"mode":"announced","updated_at":"2026-12-27T07:12:48Z",
   "official_signal":{"tweet_id":"2136995950824673692","signal_type":"promise","at":"2026-12-27T01:21:52Z",
    "summary":"Plus reset got a bit stuck, but done now. Tomorrow there is another one to celebrate the holidays. Lands by 4pm PST. https://t.co/kNRVie2zPr","window":null},
   "reset_outlook":{"display_signal":{"tweet_id":"2136995950824673692","reset_type":"global"}},
   "latest_alert":{"state":"active","id":"2136995950824673692"}});
  apply_global_forecast(&mut g,&data,now);
  assert_eq!(g.announced_deadline_at.as_deref(),Some("2026-12-28T00:00:00Z"));
  apply_global_forecast(&mut g,&data,stamp("2026-12-28T00:00:00Z"));
  assert_eq!(g.announced_deadline_at.as_deref(),Some("2026-12-28T00:00:00Z"));
  data["latest_alert"]["state"]=serde_json::json!("resolved");
  apply_global_forecast(&mut g,&data,stamp("2026-12-28T00:05:00Z"));assert!(g.announced_deadline_at.is_none());
  data["latest_alert"]["state"]=serde_json::json!("active");
  data["official_signal"]["summary"]=serde_json::json!("Maybe another reset tomorrow.");
  apply_global_forecast(&mut g,&data,now);assert!(g.announced_deadline_at.is_none());
  assert_eq!(explicit_pacific_deadline("Reset today. Lands by 4:30 pm PDT.","2026-07-09T01:00:00Z").as_deref(),Some("2026-07-08T23:30:00Z"));
  assert!(explicit_pacific_deadline("Reset sometime tomorrow. Lands by 4pm.","2026-12-27T01:21:52Z").is_none());
 }
 #[test]fn global_calendar_survives_legacy_peer_and_rejects_older_timeline(){
  let old=Global{timeline_checked_at:Some("2026-12-26T07:00:00Z".into()),
   verified_reset_times:vec!["2026-10-01T10:00:00Z".into(),"2026-12-25T22:49:12Z".into()],..Default::default()};
  let mut legacy=Global::default();
  legacy.merge_forecast(&old);assert_eq!(legacy.verified_reset_times,old.verified_reset_times);
  let mut stale=Global{timeline_checked_at:Some("2026-12-25T07:00:00Z".into()),
   verified_reset_times:vec!["2026-10-01T10:00:00Z".into()],..Default::default()};
  stale.merge_forecast(&old);assert_eq!(stale.verified_reset_times,old.verified_reset_times);
  let mut newer=Global{timeline_checked_at:Some("2026-12-26T08:00:00Z".into()),
   verified_reset_times:vec!["2026-12-25T22:49:12Z".into()],..Default::default()};
  newer.merge_forecast(&old);assert_eq!(newer.verified_reset_times.len(),1);
 }
 #[test]fn stale_credit_list_never_resurrects_consumed_id(){
  let at=1800000000000;
  let iso=|ms|chrono::DateTime::from_timestamp_millis(ms).unwrap().to_rfc3339();
  let a=Credit{id:"a".into(),expires_at:iso(at+3600_000),..Default::default()};
  let b=Credit{id:"b".into(),expires_at:iso(at+7200_000),..Default::default()};
  let initial=Credits{count:2,available:vec![a.clone(),b.clone()],checked_at:Some(iso(at)),..Default::default()};
  let terminal=initial.confirmed_used(&a,&iso(at+1000),"desktop");
  assert_eq!(terminal.available,vec![b.clone()]);
  let delayed=Credits::merged(Some(&terminal),&initial,at+2000);
  assert_eq!(delayed.available,vec![b.clone()]);
  // Eventual-consistency GET still reporting 'a' cannot undo confirmed use.
  let mut official=initial.clone();official.checked_at=Some(iso(at+3000));
  assert_eq!(Credits::merged(Some(&terminal),&official,at+3000).available,vec![b]);
  let legacy=Credits{count:2,available:initial.available.clone(),..Default::default()};
  assert_eq!(Credits::merged(Some(&terminal),&legacy,at+4000).count,1);
  // A follower's terminal proof is retained even with a newer list already present.
  let merged=Credits::merged(Some(&official),&terminal,at+4000);
  assert_eq!(merged.count,1);assert_eq!(merged.retired[0].kind,"used");
  assert_eq!(merged.observed_at(),at+3000);
 }
 #[test]fn expiry_is_exact_and_confirmed_use_wins_over_inferred_deadline(){
  let at=1800000000000;
  let iso=|ms|chrono::DateTime::from_timestamp_millis(ms).unwrap().to_rfc3339();
  let a=Credit{id:"a".into(),expires_at:iso(at+1000),..Default::default()};
  let initial=Credits{count:1,available:vec![a.clone()],checked_at:Some(iso(at)),..Default::default()};
  let absent=Credits{count:0,available:vec![],checked_at:Some(iso(at+500)),..Default::default()};
  assert!(Credits::merged(Some(&initial),&absent,at+500).retired.is_empty());
  let expired=Credits::merged(Some(&initial),&initial,at+1000);
  assert_eq!(expired.count,0);assert_eq!(expired.retired[0].kind,"expired");
  assert_eq!(expired.retired[0].at,a.expires_at);
  let used=initial.confirmed_used(&a,&iso(at+500),"android");
  let merged=Credits::merged(Some(&expired),&used,at+1000);
  assert_eq!(merged.retired[0].kind,"used");
  assert_eq!(merged.retired[0].at,iso(at+500));
 }
 #[test]fn remaining_is_reverse_of_usage(){let v=serde_json::json!({"primary_window":{"used_percent":27.0,"reset_at":1740000000}});let(p,r)=bucket(&v,"primary_window");assert_eq!(100.-p.unwrap(),73.);assert!(r.is_some());}
 #[test]fn inactive_missing_window_is_none(){let(p,r)=bucket(&Value::Null,"primary_window");assert_eq!(p,None);assert_eq!(r,None);}
 #[test]fn streamed_trigger_must_finish_before_reporting_success(){
  let finished="data: {\"type\":\"response.created\"}\n\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n";
  assert!(completed_codex_stream(finished).is_ok());
  assert!(completed_codex_stream("data: {\"type\":\"response.created\"}\n\n").is_err());
  assert!(completed_codex_stream("data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"failed\"}}}\n").is_err());
  assert!(completed_codex_stream("data: {\"type\":\"response.incomplete\"}\n").is_err());
 }

 #[test]fn banked_reset_only_below_eighty_remaining(){
  let mut u=Usage{plan:"plus".into(),five_hour:Some(0.),weekly:Some(2.),..Default::default()};
  assert!(!banked_reset_eligible(&u)); // 100% and 98% remaining
  u.weekly=Some(20.);assert!(!banked_reset_eligible(&u));
  u.weekly=Some(20.01);assert!(banked_reset_eligible(&u));
  u.weekly=Some(0.);u.five_hour=Some(21.);assert!(banked_reset_eligible(&u));
  u.plan="pro".into();assert!(!banked_reset_eligible(&u)); // Pro: weekly only
  u.weekly=Some(100.);assert!(banked_reset_eligible(&u));
  u.weekly=None;u.five_hour=Some(f64::NAN);assert!(!banked_reset_eligible(&u));
 }

}
