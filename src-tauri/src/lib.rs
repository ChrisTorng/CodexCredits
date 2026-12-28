mod api;
mod schedule;
mod storage;
mod credentials;
mod oauth;
mod engine;
mod banked_reminder;
mod locale;
#[cfg(not(target_os="android"))] mod device_sync;
#[cfg(desktop)] mod tray_status;
#[cfg(target_os="android")] mod android_bridge;
#[cfg(target_os="android")] mod legacy;

use std::{sync::{Arc,Mutex},time::Duration};
use serde::Serialize;
use tauri_plugin_notification::NotificationExt;
use tauri::{AppHandle,Emitter,Manager,WindowEvent};
#[cfg(desktop)] use tauri::menu::{Menu,MenuItem,PredefinedMenuItem};
#[cfg(desktop)] use tauri::tray::{TrayIconBuilder,TrayIconEvent,MouseButton};

struct State{
 app:AppHandle,
 db:Mutex<rusqlite::Connection>,
 settings:Mutex<schedule::Settings>,
 usage:Mutex<Option<api::Usage>>,
 credits:Mutex<Option<api::Credits>>,
 global:Mutex<Option<api::Global>>,
 last_credits:Mutex<i64>,
 last_global:Mutex<i64>,
 ntfy_status:Mutex<String>,
 armed:Mutex<Option<String>>,
 engine:Mutex<engine::Engine>,
 error:Mutex<Option<String>>,
 updating:tokio::sync::Mutex<()>,
 action:tokio::sync::Mutex<()>,
 login_busy:tokio::sync::Mutex<()>,
 #[cfg(not(target_os="android"))] sync:Mutex<device_sync::Runtime>,
 #[cfg(not(target_os="android"))] sync_io:tokio::sync::Mutex<()> ,
}
#[derive(Serialize)]
struct LocalState{
 snapshot:Snapshot,
 history:Vec<serde_json::Value>,
 events:Vec<serde_json::Value>,
}
#[derive(Serialize)]
struct Snapshot{
 settings:schedule::Settings,
 usage:Option<api::Usage>,
 credits:Option<api::Credits>,
 global:Option<api::Global>,
 ntfy_status:String,
 armed:bool,
 next:Option<engine::Next>,
 projected_busy_until:Option<i64>,
 error:Option<String>,
 signed_in:bool,
 refresh_in_progress:bool,
}
fn now()->i64{chrono::Utc::now().timestamp()}
fn token()->Result<String,String>{credentials::load()}
#[cfg(target_os="android")]
fn native_next()->Option<engine::Next>{
 let platform=android_bridge::platform_status().ok()?;
 let at=platform["next_alarm_ms"].as_i64().unwrap_or(0)/1000;
 if at<=0{return None;}
 let kind=match platform["next_event_kind"].as_str().unwrap_or("auto"){
  "recovery"=>engine::Kind::Recovery,
  "resume"=>engine::Kind::Resume,
  "anchor"=>engine::Kind::Anchor,
  "anchor_retry"=>engine::Kind::AnchorRetry,
  "chain"=>engine::Kind::Chain,
  _=>engine::Kind::Auto
 };
 Some(engine::Next{
  at,kind,auto_count:platform["next_event_auto_count"].as_u64().unwrap_or(0).min(8) as u8,
  reason:platform["next_alarm_reason"].as_str().unwrap_or("Android 排程").into()
 })
}
// Copy both scheduler fields while holding the engine mutex exactly once.
// Rust 2021 can extend a temporary MutexGuard in a struct-field tail expression
// until the end of the whole struct statement; reacquiring it deadlocks.
#[cfg(not(target_os="android"))]
fn snapshot_engine(engine_state:&Mutex<engine::Engine>,usage:Option<&api::Usage>,timestamp:i64)
 ->(Option<engine::Next>,Option<i64>){
 let e=engine_state.lock().unwrap();
 (e.next.clone(),engine::projected_busy_until(usage,&e,timestamp))
}
fn snapshot(s:&State)->Snapshot{
 let settings=s.settings.lock().unwrap().clone();
 let usage=s.usage.lock().unwrap().clone();
 #[cfg(not(target_os="android"))]
 let (next,projected_busy_until)=snapshot_engine(&s.engine,usage.as_ref(),now());
 Snapshot{
  settings,
  usage,
  credits:s.credits.lock().unwrap().clone(),
  global:s.global.lock().unwrap().clone(),
  ntfy_status:s.ntfy_status.lock().unwrap().clone(),
  armed:{
    #[cfg(target_os="android")]
    {android_bridge::banked_armed().unwrap_or(false)}
    #[cfg(not(target_os="android"))]
    {s.armed.lock().unwrap().is_some()}
   },
  next:{
    #[cfg(target_os="android")]
    {native_next()}
    #[cfg(not(target_os="android"))]
    {next}
   },
  projected_busy_until:{
   #[cfg(target_os="android")]
   {android_bridge::platform_status().ok().and_then(|v|v["projected_busy_until_ms"].as_i64()).filter(|v|*v>0).map(|v|v/1000)}
   #[cfg(not(target_os="android"))]
   {projected_busy_until}
  },
  error:s.error.lock().unwrap().clone(),
  signed_in:token().is_ok(),
  refresh_in_progress:s.updating.try_lock().is_err(),
 }
}
#[cfg(all(test,not(target_os="android")))]
#[test]
fn snapshot_engine_copy_releases_lock_and_preserves_projection(){
 let state=Mutex::new(engine::Engine{
  next:Some(engine::Next{
   at:100,kind:engine::Kind::Chain,auto_count:2,reason:"test".into()
  }),
  chain_remaining:2,chain_reset:Some(200),..Default::default()
 });
 let (next,projected)=snapshot_engine(&state,None,100);
 assert_eq!(next.unwrap().at,100);
 assert_eq!(projected,Some(200+2*5*3600));
 assert!(state.try_lock().is_ok(),"snapshot_engine must release the scheduler lock");
}
/// Independently version coupon state; the native background snapshot and the
/// encrypted relay use the identical timestamp and per-credit terminal IDs.
fn merge_credit_state(s:&State,incoming:&api::Credits)->Result<api::Credits,String>{
 let mut local=s.credits.lock().unwrap();
 let merged=api::Credits::merged(local.as_ref(),incoming,chrono::Utc::now().timestamp_millis());
 if local.as_ref()!=Some(&merged){
  let db=s.db.lock().unwrap();
  storage::save_cached(&db,"last_credits",&merged)?;
  storage::record_credit_marks(&db,&merged)?;
  *local=Some(merged.clone());
 }
 drop(local);
 #[cfg(not(target_os="android"))]
 if merged.observed_at()>0{
  let mut armed=s.armed.lock().unwrap();
  if armed.as_ref().is_some_and(|id|!merged.available.iter().any(|c|&c.id==id)){
   storage::set_meta(&s.db.lock().unwrap(),"banked_armed",None)?;
   *armed=None;
  }
 }
 Ok(merged)
}
fn merge_global_state(s:&State,incoming:&api::Global)->Result<(),String>{
 let stamp=incoming.last_reset_at.as_deref().map(api::stamp).unwrap_or(0);
 if stamp<=0||stamp>chrono::Utc::now().timestamp_millis(){return Ok(())}
 let retain=s.settings.lock().unwrap().retention_days;
 let mut global=s.global.lock().unwrap();
 if global.as_ref().and_then(|g|g.last_reset_at.as_deref()).map(api::stamp).unwrap_or(0)>stamp{return Ok(())}
 let db=s.db.lock().unwrap();
 let mut merged=incoming.clone();
 if let Some(old)=global.as_ref(){merged.merge_forecast(old);}
 storage::save_cached(&db,"last_global",&merged)?;
 storage::record_public_global_resets(&db,&[stamp/1000],retain)?;
 *global=Some(merged);
 Ok(())
}
fn record(s:&State,kind:&str,message:&str){
 #[cfg(not(target_os="android"))]
 {if !device_sync::event(s,kind,message){device_sync::local_event(s,kind,message);}}
 #[cfg(target_os="android")]
 let _=storage::event(&s.db.lock().unwrap(),kind,message);
}
fn replan(s:&State){
 let settings=s.settings.lock().unwrap().clone();
 let usage=s.usage.lock().unwrap().clone();
 let mut e=s.engine.lock().unwrap();
 if settings.mode!=schedule::Mode::Custom{e.recovery=None;}
 else if e.recovery.is_none(){
  if let Some(ref usage)=usage{
   if let Some(candidate)=engine::missed_today(&settings,usage,now()){
    if candidate.anchor_at>e.recovery_done_anchor{e.recovery=Some(candidate);}
   }
  }
 }
 e.next=engine::next_event(&settings,usage.as_ref(),&e,now());
 let recovery=e.recovery;
 let pending=e.pending;
 let done=e.recovery_done_anchor;
 let resume_done=e.resume_done_date;
 let chain_remaining=e.chain_remaining;
 let chain_reset=e.chain_reset;
  let chain_retry_at=e.chain_retry_at;
 drop(e);
 let db=s.db.lock().unwrap();
 let _=if let Some(r)=recovery{storage::save_cached(&db,"missed_anchor_recovery_v1",&r)}
 else{storage::set_meta(&db,"missed_anchor_recovery_v1",None)};
 let _=storage::set_meta(&db,"missed_anchor_recovery_done",Some(&done.to_string()));
 let _=storage::set_meta(&db,"day_resume_done_v1",resume_done.as_ref().map(|x|x.to_string()).as_deref());
 let _=storage::set_meta(&db,"chain_remaining_v1",Some(&chain_remaining.to_string()));
 let _=storage::set_meta(&db,"chain_reset_v1",chain_reset.as_ref().map(|x|x.to_string()).as_deref());
  let _=storage::set_meta(&db,"chain_retry_at_v1",chain_retry_at.as_ref().map(|x|x.to_string()).as_deref());
 let _=if let Some(p)=pending{storage::save_cached(&db,"five_pending_verification_v1",&p)}
 else{storage::set_meta(&db,"five_pending_verification_v1",None)};
}
// A zero-used primary window can contain a sliding now+5h placeholder.
// Only real usage, a previously successful local trigger, or a stable
// reset_at over multiple samples proves that a 5h window is running.
#[derive(Debug,Clone,Copy,PartialEq,Eq,Serialize)]
#[serde(rename_all="snake_case")]
enum TriggerOutcome{Started,Unchanged,Pending}
/// The Codex request can complete inside an already-running five-hour window.
/// Never report "new 5h started" without evidence that the reset anchor moved.
fn classify_trigger(before:&api::Usage,after:&api::Usage,requested_at:i64)->TriggerOutcome{
 let Some(reset)=engine::reset_timestamp(after.five_reset.as_ref())else{return TriggerOutcome::Pending};
 let previous=engine::reset_timestamp(before.five_reset.as_ref());
 let at_new_window=(reset-(requested_at+5*3600)).abs()<=180;
 let moved=previous.is_none_or(|old|reset-old>90);
 if at_new_window&&moved{return TriggerOutcome::Started;}
 // If reset is still substantially earlier than request+5h, this request
 // was processed in an existing window (e.g. 06:19, reset still 09:47).
 if reset<requested_at+4*3600+30*60{return TriggerOutcome::Unchanged;}
 if previous.is_some_and(|old|(reset-old).abs()<=90)
  &&(before.primary_confirmed||before.five_hour.is_some_and(|u|u>0.0001))
 {return TriggerOutcome::Unchanged;}
 // The idle placeholder may equal the true new reset; only subsequent
 // observations can prove whether it became a stable five-hour window.
 TriggerOutcome::Pending
}
fn confirmed_primary_at(new:&api::Usage,prev:Option<&api::Usage>,triggered_reset:Option<&String>,timestamp:i64)->bool{
 if new.five_hour.is_some_and(|p|p>0.0001){return true;}
 if new.five_hour.is_none(){return false;}
 let Some(fresh)=engine::reset_timestamp(new.five_reset.as_ref())else{return false};
 if fresh<=timestamp || fresh>timestamp+5*3600+60{return false;}
 let natural_weekly=prev.and_then(|old|engine::reset_timestamp(old.weekly_reset.as_ref()))
  .is_some_and(|r|timestamp>=r-900&&timestamp<=r+3600);
 let unexpected_weekly=prev.is_some_and(|old|
  old.weekly.zip(new.weekly).is_some_and(|(a,b)|a-b>2.))&&!natural_weekly;
 if unexpected_weekly{return false;}
 // Persisted only after this app's trigger request has completed.
 if engine::reset_timestamp(triggered_reset).is_some_and(|r|(fresh-r).abs()<=10){return true;}
 let Some(old)=prev else{return false};
 if old.five_hour.is_none(){return false;}
 let Some(previous)=engine::reset_timestamp(old.five_reset.as_ref())else{return false};
 if previous<=timestamp{return false;}
 let Some(elapsed)=chrono::DateTime::parse_from_rfc3339(&old.checked_at)
  .ok().map(|t|timestamp-t.timestamp())else{return false};
 // Wait >=2 minutes to distinguish a real fixed window from a rounded
 // sliding placeholder. A placeholder typically moves with elapsed time.
 if !(120..=6*3600).contains(&elapsed){return false;}
 let drift=(fresh-previous).abs();
 drift<=std::cmp::max(10,elapsed/5)
}
#[cfg(test)]
mod five_hour_detection_tests{
 use super::*;
 fn usage(at:i64,reset:i64,used:f64)->api::Usage{
  api::Usage{
   five_hour:Some(used),
   five_reset:Some(chrono::DateTime::<chrono::Utc>::from_timestamp(reset,0).unwrap().to_rfc3339()),
   checked_at:chrono::DateTime::<chrono::Utc>::from_timestamp(at,0).unwrap().to_rfc3339(),
   ..api::Usage::default()
  }
 }
 #[test]fn first_idle_sample_does_not_activate_five_hour(){
  let t=1_800_000_000;
  assert!(!confirmed_primary_at(&usage(t,t+5*3600,0.),None,None,t));
  assert!(!confirmed_primary_at(&usage(t,t+50*60,0.),None,None,t));
 }
 #[test]fn sliding_reset_follows_the_clock_without_starting_a_window(){
  let t=1_800_000_000;
  let old=usage(t,t+5*3600,0.);
  let next=usage(t+360,t+360+5*3600,0.);
  // Exactly the screenshot's 04:47 -> 09:47 hypothetical idle case.
  assert!(!confirmed_primary_at(&next,Some(&old),None,t+360));
  let mut buggy=old.clone();buggy.primary_confirmed=true;
  assert!(!confirmed_primary_at(&next,Some(&buggy),None,t+360));
 }
 #[test]fn fixed_reset_is_confirmed_after_multiple_zero_usage_samples(){
  let t=1_800_000_000;
  let old=usage(t,t+5*3600,0.);
  let next=usage(t+360,t+5*3600,0.);
  assert!(confirmed_primary_at(&next,Some(&old),None,t+360));
  assert!(!confirmed_primary_at(&next,None,None,t+360));
 }
 #[test]fn explicit_success_and_used_quota_confirm_the_window(){
  let t=1_800_000_000;
  let next=usage(t,t+5*3600,0.);
  assert!(confirmed_primary_at(&next,None,next.five_reset.as_ref(),t));
  assert!(confirmed_primary_at(&usage(t,t+5*3600,0.1),None,None,t));
 }
 #[test]fn invalid_and_stale_reset_are_not_confirmed(){
  let t=1_800_000_000;
  let prev=usage(t-300,t+5*3600,0.);
  assert!(!confirmed_primary_at(&usage(t,t-10,0.),Some(&prev),None,t));
  assert!(!confirmed_primary_at(&usage(t,t+2*24*3600,0.),Some(&prev),None,t));
 }
 #[test]fn global_weekly_refill_does_not_confirm_an_unchanged_idle_window(){
  let t=1_800_000_000;
  let mut old=usage(t,t+5*3600,0.);old.weekly=Some(40.);
  let mut new=usage(t+360,t+5*3600,0.);new.weekly=Some(0.);
  assert!(!confirmed_primary_at(&new,Some(&old),None,t+360));
 }
 #[test]fn minimal_request_does_not_restart_existing_5h_window(){
  let t=1_800_000_000;
  let before=usage(t-60,t+3*3600+28*60,0.);
  let after=usage(t+5,t+3*3600+28*60,0.);
  assert_eq!(classify_trigger(&before,&after,t),TriggerOutcome::Unchanged);
 }
 #[test]fn new_reset_after_completed_codex_request_confirms_new_window(){
  let t=1_800_000_000;
  let before=usage(t-60,t+3*3600+28*60,0.);
  let after=usage(t+6,t+5*3600,0.);
  assert_eq!(classify_trigger(&before,&after,t),TriggerOutcome::Started);
 }
 #[test]fn same_now_plus_five_hours_placeholder_requires_followup_sampling(){
  let t=1_800_000_000;
  let before=usage(t-60,t+5*3600,0.);
  let after=usage(t+6,t+5*3600,0.);
  assert_eq!(classify_trigger(&before,&after,t),TriggerOutcome::Pending);
 }
 #[test]fn no_reset_response_is_not_success(){
  let t=1_800_000_000;
  let before=usage(t-60,t+5*3600,0.);
  let after=api::Usage::default();
  assert_eq!(classify_trigger(&before,&after,t),TriggerOutcome::Pending);
 }

}
async fn refresh_internal(s:&State,force_aux:bool)->Result<api::Usage,String>{
 let _guard=s.updating.lock().await;
 let access=oauth::valid_access().await?;
 let mut value=api::fetch_usage(&access.token,access.account_id.as_deref()).await?;
 #[cfg(not(target_os="android"))]
 if device_sync::enabled(s)&&!device_sync::owns(s,access.account_id.as_deref()){
  device_sync::invalidate(s);

 }
 let before=s.usage.lock().unwrap().clone();
 let confirmed_reset=storage::get_meta(&s.db.lock().unwrap(),"five_trigger_verified_reset_v2");
 value.primary_confirmed=value.primary_confirmed||confirmed_primary_at(&value,before.as_ref(),confirmed_reset.as_ref(),now());
 #[cfg(not(target_os="android"))]
 {
  let queued=device_sync::enabled(s)&&device_sync::owns(s,access.account_id.as_deref())&&device_sync::sample(s,access.account_id.as_deref(),&value).is_ok();
  if !queued{
   device_sync::local_sample(s,access.account_id.as_deref(),&value)?;
  }
 }
 {
  let retain=s.settings.lock().unwrap().retention_days;
  let db=s.db.lock().unwrap();
  #[cfg(target_os="android")]
  legacy::sync_native(&db)?;
   storage::save_cached(&db,"last_usage",&value)?;
  let _=storage::cleanup(&db,retain);
  #[cfg(not(target_os="android"))]
  device_sync::clean_provenance(&db);
 }
 *s.usage.lock().unwrap()=Some(value.clone());
 *s.error.lock().unwrap()=None;
 replan(s);
 // The actual quota is available even if ancillary metadata is slow.
 let _=s.app.emit("credits:updated",());
 let check_credits={let last=s.last_credits.lock().unwrap();force_aux||now()-*last>=600};
 if check_credits{
  match api::fetch_credits(&access.token,access.account_id.as_deref()).await{
   Ok(c)=>{
    let old=s.credits.lock().unwrap().clone();
    let merged=merge_credit_state(s,&c)?;
    #[cfg(not(target_os="android"))]
    if merged.changed(old.as_ref()){let _=device_sync::queue_credits(s,access.account_id.as_deref(),&merged);}
    *s.last_credits.lock().unwrap()=now();
   }
   Err(e)=>record(s,"warning",&format!("Banked Reset 查詢失敗: {e}")),
  }
 }
 let check_global={let interval=s.global.lock().unwrap().as_ref().map(|g|g.poll_interval_seconds(now()*1000)).unwrap_or(3600);let last=s.last_global.lock().unwrap();force_aux||now()-*last>=interval};
 if check_global{
  match api::global_reset().await{
   Ok((value,verified))=>{
    let retain=s.settings.lock().unwrap().retention_days;
    // Backfill previously imported Android "unexpected_reset" events, too.
    // Do not fabricate a global reset without confirmed public evidence.
    if !verified.is_empty(){
     let db=s.db.lock().unwrap();
     #[cfg(target_os="android")]
     let _=legacy::sync_native(&db);
     let _=storage::reconcile_global_resets(&db,&verified);
     let _=storage::record_public_global_resets(&db,&verified,retain);
    }
    let _=merge_global_state(s,&value);
    *s.last_global.lock().unwrap()=now();
   }
   Err(_)=>{*s.last_global.lock().unwrap()=now();}
  }
 }
 #[cfg(desktop)]
 tray_status::refresh(&s.app,Some(&value),&s.settings.lock().unwrap().language);
 #[cfg(not(target_os="android"))]
 {
  let credits_snapshot={s.credits.lock().unwrap().clone()};
  if let Some(credits)=credits_snapshot{
   remind_expiring_banked(s,&credits).await;
  }
 }
 Ok(value)
}
#[cfg(not(target_os="android"))]
async fn remind_expiring_banked(s:&State,credits:&api::Credits){
 let Some((credit,remaining))=banked_reminder::nearest(credits,now())else{return};
 let Some((stage,description))=banked_reminder::stage(remaining)else{return};
 let settings=s.settings.lock().unwrap().clone();
 if !settings.native_notify_enabled&&settings.ntfy_topic.is_empty(){return;}
 // Do not persist the server-side credit ID in event logs.
 use sha2::{Digest,Sha256};
 let hash=Sha256::digest(credit.id.as_bytes());
 let suffix=hash[..8].iter().map(|b|format!("{b:02x}")).collect::<String>();
 let key=format!("banked_reminder_{suffix}");
 let already={
  let db=s.db.lock().unwrap();
  storage::get_meta(&db,&key).and_then(|s|s.parse::<u8>().ok()).unwrap_or(0)
 };
 if already>=stage{return;}
 // Commit first so a crash, restart, Android resume or repeated refresh
 // cannot deliver duplicate reminder notifications for this milestone.
 if storage::set_meta(&s.db.lock().unwrap(),&key,Some(&stage.to_string())).is_err(){return;}
 let expiry=chrono::DateTime::parse_from_rfc3339(&credit.expires_at)
  .map(|d|d.with_timezone(&chrono::Local).format("%-m/%-d %H:%M").to_string())
  .unwrap_or_else(|_|"—".into());
 record(s,"banked_reminder",&format!("Banked Reset {description} · 到期 {expiry}"));
 notify(s,"Banked Reset 即將到期",&format!("{description} · 到期 {expiry}")).await;
}
async fn notify(s:&State,title:&str,message:&str){
 let settings=s.settings.lock().unwrap().clone();
 let localized_title=locale::translate(title,&settings.language);let localized_message=locale::translate(message,&settings.language);
 if settings.native_notify_enabled{
  if let Err(e)=s.app.notification().builder().title(&localized_title).body(&localized_message).show(){
   record(s,"warning",&format!("Windows 通知發送失敗: {e}"));
  }
 }
 let url=settings.ntfy_topic;
 if !url.is_empty(){
  let result=api::ntfy_send(&url,&localized_title,&localized_message).await;
  *s.ntfy_status.lock().unwrap()=match result{
   Ok(_)=>format!("已發送 · {title}"),
   Err(e)=>format!("發送失敗: {e}")
  };
 }
}
#[cfg(not(target_os="android"))]
async fn trigger(s:&State,followups:u8,kind:&str,planned:Option<&engine::Next>)->Result<TriggerOutcome,String>{
 let _action=s.action.lock().await;
 if kind!="手動"&&s.engine.lock().unwrap().pending.is_some(){return Err("先前 5h 請求仍待確認".into())}
 let q=refresh_internal(s,false).await?;
 engine::can_trigger(&q,now())?;
 let access=oauth::valid_access().await?;
 let requested_at=now();
 let from_recovery=planned.is_some_and(|p|p.kind==engine::Kind::Recovery);
 let resume_date=planned.filter(|p|p.kind==engine::Kind::Resume)
  .and_then(|p|chrono::DateTime::<chrono::Utc>::from_timestamp(p.at,0))
  .map(|v|v.with_timezone(&chrono::Local).date_naive());
 let action=device_sync::begin(s,access.account_id.as_deref(),"five",kind=="手動",
  serde_json::json!({"requested_at":requested_at,"expected_reset":requested_at+5*3600,
   "prior_reset":engine::reset_timestamp(q.five_reset.as_ref()),"auto_count":followups,
   "from_recovery":from_recovery,"resume_date":resume_date})).await?;
 // Recheck AFTER acquiring the account-wide mutation mutex.
 if device_sync::enabled(s){
  match api::fetch_usage(&access.token,access.account_id.as_deref()).await {
   Ok(mut fresh)=>{
    fresh.primary_confirmed=fresh.primary_confirmed||confirmed_primary_at(&fresh,Some(&q),None,now());
    if let Err(e)=engine::can_trigger(&fresh,now()){
     device_sync::finish(s,access.account_id.as_deref(),action.as_ref(),"not_sent").await?;return Err(e)
   }},
   Err(e)=>{device_sync::finish(s,access.account_id.as_deref(),action.as_ref(),"not_sent").await?;return Err(e)}
  }
 }
 if device_sync::enabled(s)&&kind!="手動"{
  let mut e=s.engine.lock().unwrap();
  e.pending=Some(engine::PendingVerification{at:requested_at+150,expected_reset:requested_at+5*3600,auto_count:followups,from_recovery,resume_date});
  drop(e);replan(s);
 }
 // Wait for the terminal SSE response, not merely HTTP 200.
 if let Err(e)=api::trigger_minimal(&access.token,access.account_id.as_deref()).await{
  let _=device_sync::finish(s,access.account_id.as_deref(),action.as_ref(),"uncertain").await;return Err(e)
 }
 tokio::time::sleep(Duration::from_secs(2)).await;
 let mut after=refresh_internal(s,false).await?;
 let outcome=classify_trigger(&q,&after,requested_at);
 if outcome!=TriggerOutcome::Pending{s.engine.lock().unwrap().pending=None;}
 device_sync::finish(s,access.account_id.as_deref(),action.as_ref(),if outcome==TriggerOutcome::Started{"confirmed"}else{"uncertain"}).await?;
 match outcome {
  TriggerOutcome::Started=>{
   after.primary_confirmed=true;
   {
    let db=s.db.lock().unwrap();
    // v2 key intentionally excludes old false-positive 2xx-only receipts.
    storage::set_meta(&db,"five_trigger_verified_reset_v2",after.five_reset.as_deref())?;
    storage::save_cached(&db,"last_usage",&after)?;
   }
   *s.usage.lock().unwrap()=Some(after.clone());
   record(s,"trigger",&format!("{kind}5h 視窗啟動已確認"));
   if followups>0 {
    let reset=engine::reset_timestamp(after.five_reset.as_ref());
    let mut e=s.engine.lock().unwrap();
    e.chain_remaining=followups;e.chain_reset=reset;e.chain_retry_at=None;
   }
   notify(s,"Codex 5h 視窗啟動已確認",&format!("5h 剩餘 {:.0}%",100.-after.five_hour.unwrap_or(0.))).await;
  },
  TriggerOutcome::Unchanged=>{
   let reset=after.five_reset.as_deref().unwrap_or("—");
   record(s,"trigger_no_change",&format!("{kind}請求完成，但 5h 視窗未重新開始 · 原重置時間不變 · {reset}"));
   notify(s,"Codex 請求完成，5h 視窗未重啟","官方用量仍顯示原來的重置時間，沒有建立新視窗").await;
  },
  TriggerOutcome::Pending=>{
   record(s,"trigger_pending",&format!("{kind}請求完成，但 5h 視窗是否新建仍待確認"));
   notify(s,"Codex 請求完成，5h 尚待確認","尚未觀察到可確認的新視窗；不會提前宣稱已啟動").await;
  }
 }
 replan(s);
 Ok(outcome)
}
#[cfg(not(target_os="android"))]
async fn consume(s:&State,allow_partial:bool,selected:Option<String>,manual:bool)->Result<(),String>{
 let _action=s.action.lock().await;
 let current=refresh_internal(s,true).await?;
 // Always re-check the server's latest quota before redemption, even if
 // the UI previously showed an eligible state. 100%/98% must not be redeemed.
 if !api::banked_reset_eligible(&current){
  return Err("目前不需要重置：OpenAI 規定至少一項適用用量剩餘低於 80% 才能使用 Banked Reset（Your usage does not need a reset right now）".into());
 }
 if !allow_partial&&!engine::exhausted(&current){
  return Err("用量尚未用盡；如要提早重置，請選擇「立即使用（含部分用量）」".into());
 }
 let access=oauth::valid_access().await?;
 let c=api::fetch_credits(&access.token,access.account_id.as_deref()).await?;
 let credit=c.available.iter()
  .filter(|c|selected.as_ref().is_none_or(|id|id==&c.id))
  .filter_map(|c|chrono::DateTime::parse_from_rfc3339(&c.expires_at)
    .ok().map(|expiry|(c,expiry.timestamp())))
  .filter(|(_,expiry)|*expiry>now())
  .min_by(|(a,ae),(b,be)|ae.cmp(be).then_with(||a.id.cmp(&b.id)))
  .map(|(credit,_)|credit)
  .ok_or("目前沒有有效的 Banked Reset")?;
 if c.count<=0{return Err("Banked Reset 可用次數為 0".into())}
 let action=device_sync::begin(s,access.account_id.as_deref(),"banked",manual,
  serde_json::json!({"requested_at":now(),"credit_id":credit.id,"credit_expires":credit.expires_at})).await?;
 if device_sync::enabled(s){
  let fresh=api::fetch_usage(&access.token,access.account_id.as_deref()).await;
  let fresh_credits=api::fetch_credits(&access.token,access.account_id.as_deref()).await;
  if !fresh.as_ref().is_ok_and(|q|api::banked_reset_eligible(q)&&(allow_partial||engine::exhausted(q)))||
     !fresh_credits.as_ref().is_ok_and(|q|q.available.iter().any(|v|v.id==credit.id)){
    device_sync::finish(s,access.account_id.as_deref(),action.as_ref(),"not_sent").await?;
    return Err("最新用量或 Banked Reset 已變更；未發送請求".into())
  }
 }
 if !manual&&device_sync::enabled(s){
  *s.armed.lock().unwrap()=None;
  storage::set_meta(&s.db.lock().unwrap(),"banked_armed",None)?;
 }
 let windows=match api::consume_credit(&access.token,access.account_id.as_deref(),&credit.id).await{
  Ok(v)=>v,Err(e)=>{let _=device_sync::finish(s,access.account_id.as_deref(),action.as_ref(),"uncertain").await;return Err(e)}
 };
 device_sync::finish(s,access.account_id.as_deref(),action.as_ref(),if windows>0{"confirmed"}else{"uncertain"}).await?;
 if windows<=0{return Err("OpenAI 未確認重置任何用量視窗；請重新整理官方 Usage 確認 Banked Reset 仍在，避免重複嘗試".into())}
 let prior=s.credits.lock().unwrap().clone().unwrap_or(c.clone());
 let terminal=prior.confirmed_used(credit,&chrono::Utc::now().to_rfc3339(),"desktop");
 let merged=merge_credit_state(s,&terminal)?;
 let _=device_sync::queue_credits(s,access.account_id.as_deref(),&merged);
 *s.armed.lock().unwrap()=None;
 {
  let db=s.db.lock().unwrap();
  storage::set_meta(&db,"banked_armed",None)?;
  storage::set_meta(&db,"five_trigger_reset",None)?;
  storage::set_meta(&db,"five_trigger_verified_reset_v2",None)?;
 }
 tokio::time::sleep(Duration::from_secs(1)).await;
 let _=refresh_internal(s,true).await;
 record(s,"banked_reset",&format!("Banked Reset 已使用 · 重置 {windows} 個視窗"));
 notify(s,"Codex Banked Reset 完成",&format!("已重置 {windows} 個用量視窗")).await;
 replan(s);Ok(())
}
#[tauri::command]fn open_global_reset_source()->Result<(),String>{
 const SOURCE:&str="https://codex-reset.com/";
 #[cfg(target_os="android")]
 return android_bridge::open_url(SOURCE);
 #[cfg(not(target_os="android"))]
 return webbrowser::open(SOURCE).map_err(|e|e.to_string());
}
#[tauri::command]fn get_snapshot(s:tauri::State<'_,Arc<State>>)->Snapshot{snapshot(&s)}
#[tauri::command]fn set_ui_language(s:tauri::State<'_,Arc<State>>,language:String)->Result<Snapshot,String>{
 if !["system","zh-TW","en"].contains(&language.as_str()){return Err("Unsupported UI language".into());}
 #[cfg(target_os="android")]
 android_bridge::set_ui_language(&language)?;
 {
  let db=s.db.lock().unwrap();
  let mut settings=s.settings.lock().unwrap();
  let mut changed=settings.clone();
  changed.language=language.clone();
  storage::save_settings(&db,&changed)?;
  settings.language=language.clone();
 }
 #[cfg(desktop)]
 {
  let _=tray_status::localize_menu(&s.app,&language);
  tray_status::refresh(&s.app,s.usage.lock().unwrap().as_ref(),&language);
 }
 Ok(snapshot(&s))
}
#[tauri::command]fn save_settings(s:tauri::State<'_,Arc<State>>,mut settings:schedule::Settings)->Result<Snapshot,String>{
 settings.language=s.settings.lock().unwrap().language.clone();
 if !settings.valid(){return Err("設定不正確：請檢查排程、ntfy 網址與採樣間隔".into())}
 #[cfg(not(target_os="android"))]
 if device_sync::enabled(&s)&&!device_sync::leader(&s){
  let old=s.settings.lock().unwrap().clone();
  if serde_json::json!([old.mode,old.missed_anchor_policy,old.rules,old.overrides])!=serde_json::json!([settings.mode,settings.missed_anchor_policy,settings.rules,settings.overrides]){
   return Err("請在主要裝置調整共用排程".into());
  }
 }
 if settings.mode!=schedule::Mode::Off&&token().is_err(){return Err("請先登入才能啟用自動排程".into())}
 {
  let db=s.db.lock().unwrap();storage::save_settings(&db,&settings)?;
 }
 #[cfg(target_os="android")]
 android_bridge::sync_settings(&serde_json::to_string(&settings).map_err(|e|e.to_string())?)?;
 let old=s.settings.lock().unwrap().clone();
 let changed_mode=old.mode!=settings.mode;
 let changed_recovery=changed_mode||old.missed_anchor_policy!=settings.missed_anchor_policy
  ||serde_json::to_string(&old.rules).ok()!=serde_json::to_string(&settings.rules).ok()
  ||serde_json::to_string(&old.overrides).ok()!=serde_json::to_string(&settings.overrides).ok();
 *s.settings.lock().unwrap()=settings;
 if changed_recovery{
  let mut e=s.engine.lock().unwrap();e.recovery=None;e.recovery_done_anchor=0;e.pending=None;e.resume_done_date=None;e.resume_retry_at=None;
   e.chain_remaining=0;e.chain_reset=None;e.chain_retry_at=None;
 }
 if changed_mode{
  let mut e=s.engine.lock().unwrap();e.chain_remaining=0;e.chain_reset=None;e.chain_retry_at=None;
  record(&s,"mode","排程模式已變更");
 }
 replan(&s);
 #[cfg(not(target_os="android"))]
 if device_sync::enabled(&s){let state=s.inner().clone();tauri::async_runtime::spawn(async move{let _=device_sync::exchange(&state).await;let _=state.app.emit("credits:updated",());});}
 Ok(snapshot(&s))
}
#[tauri::command]async fn login_with_chatgpt(app:AppHandle,s:tauri::State<'_,Arc<State>>,ui_locale:Option<String>)->Result<Snapshot,String>{
 let _busy=s.login_busy.try_lock().map_err(|_|"登入程序已進行中")?;
 let language=ui_locale.filter(|x|x=="en"||x=="zh-TW").unwrap_or_else(||s.settings.lock().unwrap().language.clone());
 let session=oauth::browser_login(&language).await?;
 {let _action=s.action.lock().await;let _guard=s.updating.lock().await;
  #[cfg(not(target_os="android"))]
  {device_sync::invalidate(&s);
   let previous=oauth::local_account_id().ok();
   oauth::save_session(&session)?;
   if previous!=oauth::local_account_id().ok(){
    *s.usage.lock().unwrap()=None;*s.credits.lock().unwrap()=None;*s.armed.lock().unwrap()=None;
    *s.last_credits.lock().unwrap()=0;
    *s.engine.lock().unwrap()=engine::Engine::default();
    let db=s.db.lock().unwrap();
    for key in ["last_usage","last_credits","banked_armed","five_trigger_verified_reset_v2","five_pending_verification_v1","chain_remaining_v1","chain_reset_v1","chain_retry_at_v1","missed_anchor_recovery_v1","missed_anchor_recovery_done","day_resume_done_v1"]{let _=storage::set_meta(&db,key,None);}
   }
  }
  #[cfg(target_os="android")]
  {
   let previous=oauth::local_account_id().ok();
   oauth::save_session(&session)?;
   if previous!=oauth::local_account_id().ok(){
    *s.usage.lock().unwrap()=None;*s.credits.lock().unwrap()=None;
    *s.last_credits.lock().unwrap()=0;
    let db=s.db.lock().unwrap();
    for key in ["last_usage","last_credits"]{let _=storage::set_meta(&db,key,None);}
   }
  }}
 *s.error.lock().unwrap()=None;
 record(&s,"login","ChatGPT 登入成功");
 let _=app.emit("credits:updated",());Ok(snapshot(&s))
}
#[tauri::command]async fn sign_out(s:tauri::State<'_,Arc<State>>)->Result<Snapshot,String>{
 let _action=s.action.lock().await;
 let _guard=s.updating.lock().await;
 #[cfg(not(target_os="android"))] device_sync::invalidate(&s);
 credentials::sign_out()?;
 #[cfg(target_os="android")]
 android_bridge::clear_auth()?;
 *s.usage.lock().unwrap()=None;*s.credits.lock().unwrap()=None;
 *s.last_credits.lock().unwrap()=0;
 {let db=s.db.lock().unwrap();for key in ["last_usage","last_credits"]{storage::set_meta(&db,key,None)?;}}
 *s.armed.lock().unwrap()=None;
 storage::set_meta(&s.db.lock().unwrap(),"five_trigger_reset",None)?;
 storage::set_meta(&s.db.lock().unwrap(),"five_trigger_verified_reset_v2",None)?;
 storage::set_meta(&s.db.lock().unwrap(),"banked_armed",None)?;
 {
  let mut settings=s.settings.lock().unwrap();settings.mode=schedule::Mode::Off;
  let copy=settings.clone();drop(settings);
  storage::save_settings(&s.db.lock().unwrap(),&copy)?;
  #[cfg(target_os="android")]
  android_bridge::sync_settings(&serde_json::to_string(&copy).map_err(|e|e.to_string())?)?;
 }
 {let mut e=s.engine.lock().unwrap();e.chain_remaining=0;e.chain_reset=None;e.chain_retry_at=None;e.next=None;e.recovery=None;e.recovery_done_anchor=0;e.pending=None;e.resume_done_date=None;e.resume_retry_at=None;}
 storage::set_meta(&s.db.lock().unwrap(),"missed_anchor_recovery_v1",None)?;
 storage::set_meta(&s.db.lock().unwrap(),"missed_anchor_recovery_done",None)?;
 storage::set_meta(&s.db.lock().unwrap(),"day_resume_done_v1",None)?;
 storage::set_meta(&s.db.lock().unwrap(),"chain_remaining_v1",None)?;
 storage::set_meta(&s.db.lock().unwrap(),"chain_reset_v1",None)?;
  storage::set_meta(&s.db.lock().unwrap(),"chain_retry_at_v1",None)?;
 storage::set_meta(&s.db.lock().unwrap(),"five_pending_verification_v1",None)?;
 record(&s,"login","已登出；排程已關閉");
 Ok(snapshot(&s))
}
#[tauri::command]async fn refresh(app:AppHandle,s:tauri::State<'_,Arc<State>>)->Result<api::Usage,String>{
 let result=refresh_internal(&s,true).await;
 if let Err(ref e)=result{*s.error.lock().unwrap()=Some(e.clone());}
 // A manual status refresh always exchanges history, even if the official
 // quota GET failed or the unpaired/local mode needs no relay.
 let _=sync_now_inner(&s).await;
 let _=app.emit("credits:updated",());result
}
#[tauri::command]async fn manual_trigger(app:AppHandle,s:tauri::State<'_,Arc<State>>)->Result<TriggerOutcome,String>{
 #[cfg(not(target_os="android"))]
 let result=trigger(&s,0,"手動",None).await;
 #[cfg(target_os="android")]
 let result=match tokio::task::spawn_blocking(android_bridge::native_trigger).await {
  Ok(Ok(v)) if v["ok"]==true => match v["outcome"].as_str(){Some("started")=>Ok(TriggerOutcome::Started),Some("unchanged")=>Ok(TriggerOutcome::Unchanged),_=>Ok(TriggerOutcome::Pending)},
  Ok(Ok(v))=>Err(v["error"].as_str().unwrap_or("觸發未完成").to_owned()),
  Ok(Err(e))=>Err(e),Err(_)=>Err("觸發工作未完成".into())
 };
 if let Err(ref e)=result{record(&s,"error",&format!("手動 Codex 請求失敗: {e}"));}
 #[cfg(not(target_os="android"))]
 let _=device_sync::exchange(&s).await;
 let _=app.emit("credits:updated",());
 result
}
#[tauri::command]async fn banked_reset(app:AppHandle,s:tauri::State<'_,Arc<State>>,allow_partial:bool,credit_id:Option<String>)->Result<Snapshot,String>{
 let id=credit_id.filter(|v|!v.is_empty()).ok_or("請選定 Banked Reset")?;
 #[cfg(target_os="android")]
 {
  let _action=s.action.lock().await;

  let applied=tokio::task::spawn_blocking(move||android_bridge::consume_banked(allow_partial,&id))
   .await.map_err(|e|e.to_string())??;
  let _=refresh_internal(&s,true).await;
  let _=app.emit("credits:updated",());
  if !applied{return Err("原選定的 Banked Reset 未使用；請檢查最新用量與歷程".into())}
 }
 #[cfg(not(target_os="android"))]
 {
  consume(&s,allow_partial,Some(id),true).await?;
  let _=device_sync::exchange(&s).await;
 }
 let _=app.emit("credits:updated",());Ok(snapshot(&s))
}
#[tauri::command]fn toggle_banked_armed(s:tauri::State<'_,Arc<State>>,credit_id:Option<String>)->Result<Snapshot,String>{
 #[cfg(not(target_os="android"))]
 if device_sync::enabled(&s)&&!device_sync::leader(&s){return Err("請在主要裝置調整共用排程".into());}
 #[cfg(target_os="android")]
 let was_armed=android_bridge::banked_armed()?;
 #[cfg(not(target_os="android"))]
 let was_armed=s.armed.lock().unwrap().is_some();
 let next=if was_armed{None}else{
  let id=credit_id.filter(|v|!v.is_empty()).ok_or("請選定 Banked Reset")?;
  let credit=s.credits.lock().unwrap().as_ref()
   .and_then(|x|x.available.iter().find(|c|c.id==id&&engine::reset_timestamp(Some(&c.expires_at)).is_some_and(|r|r>now())).map(|c|c.id.clone()))
   .ok_or("選定的 Banked Reset 已不可用")?;
  Some(credit)
 };
 #[cfg(target_os="android")]
 {
  android_bridge::arm_banked(next.as_deref())?;
  storage::set_meta(&s.db.lock().unwrap(),"banked_armed",None)?;
 }
 #[cfg(not(target_os="android"))]
 {
  storage::set_meta(&s.db.lock().unwrap(),"banked_armed",next.as_deref())?;
  *s.armed.lock().unwrap()=next.clone();
 }
 record(&s,"banked_reset",if next.is_some(){"Banked Reset 用盡後自動使用一次 · 已待命"}else{"取消 Banked Reset 待命"});
 #[cfg(not(target_os="android"))]
 if device_sync::enabled(&s){let state=s.inner().clone();tauri::async_runtime::spawn(async move{let _=device_sync::exchange(&state).await;let _=state.app.emit("credits:updated",());});}
 Ok(snapshot(&s))
}
#[tauri::command]async fn ntfy_test(s:tauri::State<'_,Arc<State>>)->Result<String,String>{
 let settings=s.settings.lock().unwrap().clone();let url=settings.ntfy_topic;
 if url.is_empty(){return Err("請先儲存 ntfy 網址".into())}
 let result=api::ntfy_send(&url,&locale::translate("Codex Credits 測試",&settings.language),&locale::translate("ntfy 通知測試成功",&settings.language)).await;
 let msg=match &result{Ok(_)=>"已發送測試通知".into(),Err(e)=>format!("發送失敗: {e}")};
 *s.ntfy_status.lock().unwrap()=msg;
 result?;Ok(s.ntfy_status.lock().unwrap().clone())
}
#[tauri::command]fn native_notify_test(s:tauri::State<'_,Arc<State>>)->Result<String,String>{
 let settings=s.settings.lock().unwrap().clone();if !settings.native_notify_enabled{return Err("請先開啟系統通知".into())}
 s.app.notification().builder().title(locale::translate("Codex Credits 測試",&settings.language)).body(locale::translate("系統通知已啟用",&settings.language))
  .show().map_err(|e|e.to_string())?;
 Ok("已送出測試通知".into())
}
#[tauri::command]fn get_local_state(s:tauri::State<'_,Arc<State>>)->Result<LocalState,String>{
 #[cfg(not(target_os="android"))]
 if token().is_ok(){
  let old=s.credits.lock().unwrap().clone();
  if let Some(ref credit)=old{
   if let Ok(merged)=merge_credit_state(&s,credit){
    if merged.changed(old.as_ref()){
     let account=oauth::local_account_id().ok();
     let _=device_sync::queue_credits(&s,account.as_deref(),&merged);
    }
   }
  }
 }
 // Restore the most recent native background observation without making
 // a network request. Never replace newer foreground data or import after sign-out.
 #[cfg(target_os="android")]
 if token().is_ok(){
  if let Ok(platform)=android_bridge::platform_status(){
   if let Ok(credits)=serde_json::from_value::<api::Credits>(platform["credits"].clone()){
    let _=merge_credit_state(&s,&credits);
   }
   if let Ok(global)=serde_json::from_value::<api::Global>(platform["global"].clone()){
    let _=merge_global_state(&s,&global);
   }
   if let Some(plan)=platform["sync_plan"].as_object(){
    let local_settings=s.settings.lock().unwrap().clone();
    if let Ok(mut settings)=serde_json::to_value(local_settings){
     for field in ["mode","missed_anchor_policy","rules","overrides"]{if let Some(v)=plan.get(field){settings[field]=v.clone();}}
     if let Ok(settings)=serde_json::from_value::<schedule::Settings>(settings){
      if settings.valid(){let _=storage::save_settings(&s.db.lock().unwrap(),&settings);*s.settings.lock().unwrap()=settings;}
     }
    }
   }
   if let Ok(candidate)=serde_json::from_value::<api::Usage>(platform["usage"].clone()){
    let stamp=chrono::DateTime::parse_from_rfc3339(&candidate.checked_at).ok();
    let restored={
     let mut usage=s.usage.lock().unwrap();
     let old=usage.as_ref().and_then(|u|chrono::DateTime::parse_from_rfc3339(&u.checked_at).ok());
     if stamp.as_ref().is_some_and(|b|old.as_ref().is_none_or(|a|b>a)){
      *usage=Some(candidate.clone());true
     }else{false}
    };
    if restored{
     let _=storage::save_cached(&s.db.lock().unwrap(),"last_usage",&candidate);
     *s.error.lock().unwrap()=None;
    }
   }
  }
 }
 let (history,events)={
  let db=s.db.lock().unwrap();
  #[cfg(target_os="android")]
  legacy::sync_native(&db)?;
  (storage::history(&db)?,storage::events(&db)?)
 };
 Ok(LocalState{snapshot:snapshot(&s),history,events})
}
fn defer_scheduled_retry(s:&State,planned:&engine::Next,seconds:i64){
 let mut e=s.engine.lock().unwrap();
 if planned.kind==engine::Kind::Resume{
  e.resume_retry_at=Some(now()+seconds);
  drop(e);replan(s);return;
 }
 if planned.kind==engine::Kind::Recovery{
  if let Some(ref mut r)=e.recovery{r.at=now()+seconds;}
  drop(e);replan(s);return;
 }
 if planned.kind==engine::Kind::Verify{
  if let Some(ref mut p)=e.pending{p.at=now()+seconds;}
  drop(e);replan(s);return;
 }
  if planned.kind==engine::Kind::Chain{
   e.chain_retry_at=Some(now()+seconds);
   drop(e);replan(s);return;
  }
  if matches!(planned.kind,engine::Kind::Anchor|engine::Kind::AnchorRetry){
   e.recovery=Some(engine::Recovery{anchor_at:planned.at,at:now()+seconds,auto_count:planned.auto_count});
   drop(e);replan(s);return;
  }
 e.next=Some(engine::Next{
  at:now()+seconds,kind:planned.kind,auto_count:planned.auto_count,
  reason:format!("失敗後 {} 分鐘再檢查",seconds/60),
 });
}
#[cfg(not(target_os="android"))]
async fn run_planned(s:&State,planned:engine::Next){

 let mode=s.settings.lock().unwrap().mode.clone();
 if mode==schedule::Mode::Off{return;}
 if engine::is_stale(now(),planned.at){
  record(s,"scheduler","略過睡眠或程式暫停期間逾期的排程");
  replan(s);return;
 }
 // Re-check server state on every scheduled action.
 let quota=match refresh_internal(s,false).await{
  Ok(v)=>v,Err(e)=>{record(s,"error",&format!("排程查詢失敗: {e}"));defer_scheduled_retry(s,&planned,900);return}
 };
 if planned.kind==engine::Kind::Recovery&&engine::confirmed(&quota,now()){
  if let Some(reset)=engine::reset_timestamp(quota.five_reset.as_ref()){
   if reset>now(){
    {let mut e=s.engine.lock().unwrap();if let Some(ref mut r)=e.recovery{r.at=reset+15;}}
    record(s,"scheduler","補接續時現有 5h 仍有效，延至實際重置後");
    replan(s);return;
   }
  }
 }
 if planned.kind==engine::Kind::Verify{
  let actual_reset=engine::reset_timestamp(quota.five_reset.as_ref());
  // Do not hold a std::sync::MutexGuard across the async notification.
  let verification={
   let mut e=s.engine.lock().unwrap();
   if let Some(pending)=e.pending.take(){
    let fixed=engine::confirmed(&quota,now())
     && actual_reset.is_some_and(|r|(r-pending.expected_reset).abs()<=20);
    if fixed{
      e.chain_remaining=pending.auto_count;
      e.chain_reset=if pending.auto_count>0{actual_reset}else{None};
      e.chain_retry_at=None;
     if pending.from_recovery{
      if let Some(r)=e.recovery.take(){e.recovery_done_anchor=r.anchor_at;}
     }
     if let Some(date)=pending.resume_date{e.resume_done_date=Some(date);e.resume_retry_at=None;}
    }else{
      if pending.from_recovery{if let Some(ref mut r)=e.recovery{r.at=now()+900;}}
      else if pending.resume_date.is_some(){e.resume_retry_at=Some(now()+900);}
      else if e.chain_remaining>0{
       e.chain_retry_at=Some(now()+900);
       if let Some(actual)=actual_reset.filter(|v|*v>now()){e.chain_reset=Some(actual);}
      }else{
       e.recovery=Some(engine::Recovery{
        anchor_at:pending.at.saturating_sub(150),at:now()+900,auto_count:pending.auto_count});
      }
    }
    Some(fixed)
   }else{None}
  };
  match verification{
   Some(true)=>{
    record(s,"scheduler","已確認先前請求啟動 5h，後續接續排程恢復");
    notify(s,"Codex 5h 啟動已確認","後續自動接續排程已恢復").await;
   },
   Some(false)=>record(s,"scheduler","無法確認上一筆請求建立新 5h，保留下一次排程"),
   None=>{},
  }
  replan(s);return;
 }
 if mode==schedule::Mode::Custom&&engine::confirmed(&quota,now()){
  let actual_reset=engine::reset_timestamp(quota.five_reset.as_ref()).unwrap_or(now());
  let remaining=actual_reset-now();
  if remaining>60&&planned.kind==engine::Kind::Chain{
   s.engine.lock().unwrap().chain_reset=Some(actual_reset);
   record(s,"scheduler","目前 5h 視窗延後重置，接續改以官方最新時間為準");
   replan(s);return;
  }
  if remaining>=0&&remaining<=60{
   s.engine.lock().unwrap().next=Some(engine::Next{
    at:now()+remaining+15,
     kind:if matches!(planned.kind,engine::Kind::Anchor|engine::Kind::AnchorRetry)
      {engine::Kind::AnchorRetry}else{planned.kind},
     auto_count:planned.auto_count,
    reason:"等候 5 小時重置".into()});
   return;
  }
 }
  if let Err(e)=engine::can_trigger(&quota,now()){
   record(s,"scheduler",&format!("略過排程: {e}"));
   if matches!(planned.kind,engine::Kind::Resume|engine::Kind::Chain)&&engine::blocked(&quota){
    defer_scheduled_retry(s,&planned,900);
   }else{replan(s);}
   return;
  }
 let followups=if mode==schedule::Mode::Custom{
  if planned.kind==engine::Kind::Chain{s.engine.lock().unwrap().chain_remaining.saturating_sub(1)}
  else{planned.auto_count}
 }else{0};
 match trigger(s,followups,"排程",Some(&planned)).await{
  Ok(TriggerOutcome::Started)=>{
   if planned.kind==engine::Kind::Resume{
    let mut e=s.engine.lock().unwrap();
    e.resume_done_date=chrono::DateTime::<chrono::Utc>::from_timestamp(planned.at,0)
      .map(|v|v.with_timezone(&chrono::Local).date_naive());
    e.resume_retry_at=None;
   }
   if planned.kind==engine::Kind::Recovery{
    let mut e=s.engine.lock().unwrap();
    if let Some(r)=e.recovery.take(){e.recovery_done_anchor=r.anchor_at;}
    drop(e);
    record(s,"scheduler","錨點失敗後已成功補接續");
   }
  },
  Ok(TriggerOutcome::Unchanged)=>{
   if planned.kind==engine::Kind::Recovery{
    let latest_reset={s.usage.lock().unwrap().as_ref().and_then(|u|engine::reset_timestamp(u.five_reset.as_ref()))};
    let mut e=s.engine.lock().unwrap();
    if let Some(ref mut r)=e.recovery{
     r.at=latest_reset.filter(|t|*t>now()).map(|v|v+15).unwrap_or(now()+900);
    }
    drop(e);replan(s);return;
   }
   replan(s);
   let confirmed={s.usage.lock().unwrap().as_ref().is_some_and(|u|engine::confirmed(u,now()))};
   if !confirmed{defer_scheduled_retry(s,&planned,900);}
   return;
  },
  Ok(TriggerOutcome::Pending)=>{
   let latest_reset={s.usage.lock().unwrap().as_ref()
    .and_then(|u|engine::reset_timestamp(u.five_reset.as_ref()))};
   let plausible=latest_reset.is_some_and(|r|(r-(now()+5*3600)).abs()<=180);
   if plausible{
    let mut e=s.engine.lock().unwrap();
    e.pending=Some(engine::PendingVerification{
     at:now()+150,expected_reset:latest_reset.unwrap(),auto_count:followups,
     from_recovery:planned.kind==engine::Kind::Recovery,
     resume_date:if planned.kind==engine::Kind::Resume{
      chrono::DateTime::<chrono::Utc>::from_timestamp(planned.at,0)
       .map(|v|v.with_timezone(&chrono::Local).date_naive())
     }else{None},
    });
    drop(e);
    record(s,"scheduler","Codex 請求完成，2 分鐘後核對 5h 視窗後才接續");
    replan(s);
   }else{
    defer_scheduled_retry(s,&planned,900);
   }
   return;
  },
  Err(e)=>{
   record(s,"error",&format!("排程觸發失敗: {e}"));
   notify(s,"Codex 排程錯誤",&e).await;
   // A network error after POST cannot prove the server rejected it.
   defer_scheduled_retry(s,&planned,900);
   return;
  }
 }
 if planned.kind==engine::Kind::Chain&&followups==0{
  let mut e=s.engine.lock().unwrap();e.chain_remaining=0;e.chain_reset=None;e.chain_retry_at=None;
 }
 replan(s);
}
async fn sync_now_inner(s:&State)->Result<serde_json::Value,String>{
 #[cfg(not(target_os="android"))]
 {serde_json::to_value(device_sync::sync_now(s).await).map_err(|_|"同步格式錯誤".into())}
 #[cfg(target_os="android")]
 {
  let _update=s.updating.lock().await;
  // One-time repair of the formerly native-capped history, scoped by the
  // native verified account boundary. Keep the SQLite original untouched.
  if let Ok(Ok(status))=tokio::task::spawn_blocking(android_bridge::sync_status).await {
   if status["paired"]==true{
    if let Some(since)=status["history_since_ms"].as_i64().filter(|v|*v>=0){
     let marker=format!("android_sync_cache_backfill_v1:{since}");
     let retain=s.settings.lock().unwrap().retention_days;
     let payload={
      let db=s.db.lock().unwrap();
      if storage::get_meta(&db,&marker).is_none(){
       legacy::android_history_for_sync(&db,since,retain).ok().map(|records|serde_json::json!({"history_since_ms":since,"records":records}).to_string())
      }else{None}
     };
     if let Some(payload)=payload{
      if let Ok(Ok(imported))=tokio::task::spawn_blocking(move||android_bridge::sync_history(&payload)).await{
       if imported["paired"]==true&&imported["history_since_ms"]==since&&imported["history_imported"].as_u64().is_some(){
        let _=storage::set_meta(&s.db.lock().unwrap(),&marker,Some("done"));
       }
      }
     }
    }
   }
  }
  let status=tokio::task::spawn_blocking(android_bridge::sync_now).await.map_err(|_|"同步工作失敗")??;
  legacy::sync_native(&s.db.lock().unwrap())?;
  if let Ok(platform)=android_bridge::platform_status(){
   if let Ok(credits)=serde_json::from_value::<api::Credits>(platform["credits"].clone()){let _=merge_credit_state(s,&credits);}
   if let Ok(global)=serde_json::from_value::<api::Global>(platform["global"].clone()){let _=merge_global_state(s,&global);}
  }
  Ok(status)
 }
}
#[tauri::command]
async fn sync_now(app:AppHandle,s:tauri::State<'_,Arc<State>>)->Result<serde_json::Value,String>{
 let status=sync_now_inner(&s).await;
 let _=app.emit("credits:updated",());
 status
}
#[tauri::command]
async fn sync_status(s:tauri::State<'_,Arc<State>>)->Result<serde_json::Value,String>{
 #[cfg(not(target_os="android"))] {serde_json::to_value(device_sync::status(&s)).map_err(|_|"同步格式錯誤".into())}
 #[cfg(target_os="android")] {let _=s;tokio::task::spawn_blocking(android_bridge::sync_status).await.map_err(|_|"同步工作失敗")?}
}
#[tauri::command]
async fn sync_configure(s:tauri::State<'_,Arc<State>>,endpoint:String,code:String,include_history:bool)->Result<serde_json::Value,String>{
 #[cfg(not(target_os="android"))] {serde_json::to_value(device_sync::configure(&s,endpoint,code,include_history).await?).map_err(|_|"同步格式錯誤".into())}
 #[cfg(target_os="android")] {
  let _=s;let payload=serde_json::json!({"endpoint":endpoint,"code":code,"includeHistory":include_history}).to_string();
  tokio::task::spawn_blocking(move||android_bridge::sync_configure(&payload)).await.map_err(|_|"同步工作失敗")?
 }
}
#[tauri::command]
async fn sync_disable(s:tauri::State<'_,Arc<State>>)->Result<serde_json::Value,String>{
 #[cfg(not(target_os="android"))] {serde_json::to_value(device_sync::disable(&s).await?).map_err(|_|"同步格式錯誤".into())}
 #[cfg(target_os="android")] {let _=s;tokio::task::spawn_blocking(android_bridge::sync_disable).await.map_err(|_|"同步工作失敗")?}
}
#[tauri::command]
fn android_platform_status()->Result<serde_json::Value,String>{
 #[cfg(target_os="android")]
 {android_bridge::platform_status()}
 #[cfg(not(target_os="android"))]
 {Err("僅 Android 支援".into())}
}
#[tauri::command]
fn android_open_system_settings(kind:String)->Result<(),String>{
 #[cfg(target_os="android")]
 {android_bridge::open_system_settings(&kind)}
 #[cfg(not(target_os="android"))]
 {let _=kind;Err("僅 Android 支援".into())}
}
#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run(){
 let mut builder=tauri::Builder::default().plugin(tauri_plugin_notification::init());
 #[cfg(desktop)]
 {
  builder=builder.plugin(tauri_plugin_single_instance::init(|app,_args,_cwd|{
   if let Some(w)=app.get_webview_window("main"){let _=w.show();let _=w.set_focus();}
  }));
 }
 builder
 .setup(|app|{
  let handle=app.handle().clone();
  let path=handle.path().app_data_dir()?;std::fs::create_dir_all(&path)?;
  let db=storage::open(&path.join("codexcredits.sqlite3")).map_err(std::io::Error::other)?;
  #[cfg(target_os="android")]
  if storage::get_meta(&db,"android_quota_cutover_ms_v2").is_none(){
   // Discard ambiguous old samples; keep sign-in, settings and events.
   db.execute("DELETE FROM samples",[]).map_err(std::io::Error::other)?;
   let cutoff=chrono::Utc::now().timestamp_millis().to_string();
   storage::set_meta(&db,"android_quota_cutover_ms_v2",Some(&cutoff)).map_err(std::io::Error::other)?;
  }
  #[cfg(target_os="android")]
  let migration_error=legacy::import(&db).err();
  let settings=storage::get_settings(&db);
  // Restore last known quota before OAuth or any network call.
  let cached_usage=storage::restore_usage(&db);
  let cached_credits=storage::get_cached::<api::Credits>(&db,"last_credits");
  let cached_global=storage::get_cached::<api::Global>(&db,"last_global");
  #[cfg(not(target_os="android"))]
  let armed=storage::get_meta(&db,"banked_armed");
  let recovery=storage::get_cached::<engine::Recovery>(&db,"missed_anchor_recovery_v1");
  let pending=storage::get_cached::<engine::PendingVerification>(&db,"five_pending_verification_v1");
  let chain_remaining=storage::get_meta(&db,"chain_remaining_v1")
    .and_then(|v|v.parse::<u8>().ok()).unwrap_or(0).min(6);
   let chain_reset=storage::get_meta(&db,"chain_reset_v1")
    .and_then(|v|v.parse::<i64>().ok());
    let chain_retry_at=storage::get_meta(&db,"chain_retry_at_v1")
     .and_then(|v|v.parse::<i64>().ok());
   let resume_done=storage::get_meta(&db,"day_resume_done_v1")
    .and_then(|v|chrono::NaiveDate::parse_from_str(&v,"%Y-%m-%d").ok());
   let recovery_done=storage::get_meta(&db,"missed_anchor_recovery_done")
   .and_then(|v|v.parse::<i64>().ok()).unwrap_or(0);
  #[cfg(target_os="android")]
  let armed={let _=storage::set_meta(&db,"banked_armed",None);None};
  let state=Arc::new(State{
   app:handle.clone(),db:Mutex::new(db),settings:Mutex::new(settings),usage:Mutex::new(cached_usage),
   credits:Mutex::new(cached_credits),global:Mutex::new(cached_global),last_credits:Mutex::new(0),last_global:Mutex::new(0),
   ntfy_status:Mutex::new("尚未測試".into()),armed:Mutex::new(armed),
   engine:Mutex::new(engine::Engine{recovery,recovery_done_anchor:recovery_done,pending,resume_done_date:resume_done,chain_remaining,chain_reset,chain_retry_at,..Default::default()}),error:Mutex::new({
    #[cfg(target_os="android")] {migration_error}
    #[cfg(not(target_os="android"))] {None}
   }),
   updating:tokio::sync::Mutex::new(()),action:tokio::sync::Mutex::new(()),
   login_busy:tokio::sync::Mutex::new(()),
   #[cfg(not(target_os="android"))] sync:Mutex::new(device_sync::Runtime::default()),
   #[cfg(not(target_os="android"))] sync_io:tokio::sync::Mutex::new(())
  });
  app.manage(state.clone());
  #[cfg(desktop)]
  {
  let language=state.settings.lock().unwrap().language.clone();
  let show=MenuItem::with_id(app,"show",locale::translate("開啟 Codex Credits",&language),true,None::<&str>)?;
  let quit=MenuItem::with_id(app,"quit",locale::translate("結束並停止監測",&language),true,None::<&str>)?;
  let separator=PredefinedMenuItem::separator(app)?;
  let menu=Menu::with_items(app,&[&show,&separator,&quit])?;
  // Match the Android launcher image and the Windows executable/taskbar icon.
  // The previous 16px blue placeholder was unrelated to the app icon.
  let icon=app.default_window_icon()
   .ok_or_else(||std::io::Error::other("Bundled Codex Credits icon is missing"))?
   .clone();
  if let Some(window)=app.get_webview_window("main"){
   window.set_icon(icon.clone())?;
  }
  TrayIconBuilder::with_id("quota").icon(tray_status::icon(None,now())).tooltip(locale::translate("Codex Credits · 正在取得用量",&language)).show_menu_on_left_click(false).menu(&menu)
   .on_tray_icon_event(|tray,event|{
     if let TrayIconEvent::DoubleClick{button:MouseButton::Left,..}=event{
       if let Some(window)=tray.app_handle().get_webview_window("main"){
         let _=window.show();let _=window.unminimize();let _=window.set_focus();
       }
     }
   })
   .on_menu_event(|app,event|match event.id.as_ref(){
     "show"=>{if let Some(w)=app.get_webview_window("main"){let _=w.show();let _=w.set_focus();}},
     "quit"=>app.exit(0),_=>{}
   }).build(app)?;
  }
  #[cfg(not(target_os="android"))]
  tauri::async_runtime::spawn(async move{
   // Respect paired-device election before any background quota refresh.
   let _=device_sync::exchange(&state).await;
   // First obtain a fresh quota after restart; never replay old persisted alarms.
   if token().is_ok()&&device_sync::leader(&state){
    if let Err(e)=refresh_internal(&state,true).await{
     *state.error.lock().unwrap()=Some(e);
    }
    // The first refresh must update the UI as well, not only periodic polls.
    let _=handle.emit("credits:updated",());
   }
   let mut last_sample=now();
   let mut last_sync=0;
   loop{
    tokio::time::sleep(Duration::from_secs(2)).await;
    #[cfg(desktop)]
    if now()%60<2{
      let usage=state.usage.lock().unwrap().clone();
      tray_status::refresh(&handle,usage.as_ref(),&state.settings.lock().unwrap().language);
    }
    if device_sync::enabled(&state)&&now()-last_sync>=120{
     last_sync=now();let _=device_sync::exchange(&state).await;
     let _=handle.emit("credits:updated",());
    }
    let interval=if state.armed.lock().unwrap().is_some(){120}else{state.settings.lock().unwrap().sampling_minutes.clamp(10,60) as i64*60};
    if device_sync::leader(&state)&&now()-last_sample>=interval{
     last_sample=now();
     if token().is_ok(){
      if let Err(e)=refresh_internal(&state,false).await{*state.error.lock().unwrap()=Some(e);}
      #[cfg(not(target_os="android"))]
      let armed_id={state.armed.lock().unwrap().clone()};
     #[cfg(not(target_os="android"))]
     if let Some(id)=armed_id{
       let exhausted=state.usage.lock().unwrap().as_ref().is_some_and(engine::exhausted);
       if exhausted{
        // Disarm before redemption to guarantee one-shot even if response is ambiguous.
        if !device_sync::enabled(&state){
         *state.armed.lock().unwrap()=None;
         let _=storage::set_meta(&state.db.lock().unwrap(),"banked_armed",None);
        }
        if let Err(e)=consume(&state,false,Some(id),false).await{record(&state,"error",&format!("自動 Banked Reset 未完成: {e}"));}
        let _=device_sync::exchange(&state).await;
       }
      }
      let _=handle.emit("credits:updated",());
     }
    }
    #[cfg(not(target_os="android"))]
    let due={
     let mut engine=state.engine.lock().unwrap();
     if engine.next.as_ref().is_some_and(|e|e.at<=now())&&device_sync::may_run(&state){engine.next.take()}else{None}
    };
    #[cfg(not(target_os="android"))]
    if let Some(next)=due{
     run_planned(&state,next).await;
     let _=device_sync::exchange(&state).await;
     let _=handle.emit("credits:updated",());
    }
   }
  });
  #[cfg(target_os="android")]
  tauri::async_runtime::spawn(async move {
   // Android's native AlarmManager/JobScheduler already runs in the background.
   // Do not keep a second, two-second polling loop alive in the Tauri process.
   if token().is_ok() {
    if let Err(e)=refresh_internal(&state,true).await{
     *state.error.lock().unwrap()=Some(e);
    }
    let _=handle.emit("credits:updated",());
   }
  });
  Ok(())
 }).on_window_event(|window,event|{
  #[cfg(desktop)]
   if let WindowEvent::CloseRequested{api,..}=event{api.prevent_close();let _=window.hide();}
   #[cfg(mobile)]
   let _=(window,event);
 })
 .invoke_handler(tauri::generate_handler![
  get_snapshot,open_global_reset_source,set_ui_language,save_settings,login_with_chatgpt,sign_out,refresh,manual_trigger,
  banked_reset,toggle_banked_armed,ntfy_test,native_notify_test,get_local_state,
  android_platform_status,android_open_system_settings,sync_status,sync_now,sync_configure,sync_disable
 ])
 .run(tauri::generate_context!()).expect("CodexCredits could not start");
}
