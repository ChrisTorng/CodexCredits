use std::path::Path;
use chrono::Utc;
use rusqlite::{params,Connection};
use crate::schedule::Settings;

pub fn open(path:&Path)->Result<Connection,String>{
 let conn=Connection::open(path).map_err(|e|e.to_string())?;
 conn.execute_batch("PRAGMA journal_mode=WAL;
  CREATE TABLE IF NOT EXISTS kv(key TEXT PRIMARY KEY,value TEXT NOT NULL);
  CREATE TABLE IF NOT EXISTS samples(id INTEGER PRIMARY KEY,at TEXT NOT NULL,five_hour REAL,weekly REAL,five_reset TEXT,weekly_reset TEXT,primary_confirmed INTEGER);
  CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY,at TEXT NOT NULL,kind TEXT NOT NULL,detail TEXT NOT NULL);
  CREATE INDEX IF NOT EXISTS idx_samples_at ON samples(at);
  CREATE INDEX IF NOT EXISTS idx_events_at ON events(at);").map_err(|e|e.to_string())?;
 let has_confirmation={
  let mut stmt=conn.prepare("PRAGMA table_info(samples)").map_err(|e|e.to_string())?;
  let names=stmt.query_map([],|r|r.get::<_,String>(1)).map_err(|e|e.to_string())?
   .collect::<Result<Vec<_>,_>>().map_err(|e|e.to_string())?;
  names.iter().any(|name|name=="primary_confirmed")
 };
 if !has_confirmation{conn.execute("ALTER TABLE samples ADD COLUMN primary_confirmed INTEGER",[]).map_err(|e|e.to_string())?;}
 Ok(conn)
}
pub fn get_meta(db:&Connection,key:&str)->Option<String>{
 db.query_row("SELECT value FROM kv WHERE key=?1",params![key],|r|r.get::<_,String>(0)).ok()
}
pub fn set_meta(db:&Connection,key:&str,value:Option<&str>)->Result<(),String>{
 if let Some(text)=value{
  db.execute("INSERT INTO kv(key,value) VALUES(?1,?2) ON CONFLICT(key) DO UPDATE SET value=excluded.value",params![key,text])
   .map_err(|e|e.to_string())?;
 }else{
  db.execute("DELETE FROM kv WHERE key=?1",params![key]).map_err(|e|e.to_string())?;
 }
 Ok(())
}
pub fn get_cached<T:serde::de::DeserializeOwned>(db:&Connection,key:&str)->Option<T>{
 get_meta(db,key).and_then(|v|serde_json::from_str::<T>(&v).ok())
}
pub fn save_cached<T:serde::Serialize>(db:&Connection,key:&str,value:&T)->Result<(),String>{
 let raw=serde_json::to_string(value).map_err(|e|e.to_string())?;
 set_meta(db,key,Some(&raw))
}
/// Instant first paint: older releases stored samples, not the account snapshot.
pub fn restore_usage(db:&Connection)->Option<crate::api::Usage>{
 if let Some(cached)=get_cached::<crate::api::Usage>(db,"last_usage"){return Some(cached)}
 let (at,five_hour,weekly,five_reset,weekly_reset):(
   String,Option<f64>,Option<f64>,Option<String>,Option<String>)=
  db.query_row("SELECT at,five_hour,weekly,five_reset,weekly_reset FROM samples ORDER BY julianday(at) DESC,id DESC LIMIT 1",
   [],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?,r.get(4)?))).ok()?;
 let stamp=chrono::DateTime::parse_from_rfc3339(&at).ok()?.timestamp();
 let confirmed=five_hour.is_some_and(|v|v>0.0001)&&
  five_reset.as_deref().and_then(|v|chrono::DateTime::parse_from_rfc3339(v).ok())
   .is_some_and(|r|r.timestamp()>stamp&&r.timestamp()<=stamp+5*3600+60);
 // These values are a previous observation, not permission to trigger.
 Some(crate::api::Usage{five_hour,weekly,five_reset,weekly_reset,checked_at:at,
  plan:"—".into(),allowed:false,limit_reached:false,primary_confirmed:confirmed})
}

pub fn get_settings(db:&Connection)->Settings{
 db.query_row("SELECT value FROM kv WHERE key='settings'",[],|r|r.get::<_,String>(0))
  .ok().and_then(|x|serde_json::from_str(&x).ok()).unwrap_or_default()
}
pub fn save_settings(db:&Connection,s:&Settings)->Result<(),String>{
 if !s.valid(){return Err("設定值超出允許範圍".into());}
 let json=serde_json::to_string(s).map_err(|e|e.to_string())?;
 db.execute("INSERT INTO kv(key,value) VALUES('settings',?1) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
  params![json]).map_err(|e|e.to_string())?;
 Ok(())
}
pub fn add_sample(db:&Connection,five:Option<f64>,weekly:Option<f64>,f_reset:Option<&str>,w_reset:Option<&str>)->Result<(),String>{
 // Android: coalesce snapshots within 30 seconds to avoid noisy duplicate samples.
 let old:Option<(i64,String)>=db.query_row("SELECT id,at FROM samples ORDER BY id DESC LIMIT 1",[],|r|Ok((r.get(0)?,r.get(1)?))).ok();
 let now=Utc::now();
 if let Some((id,at))=old{
  if chrono::DateTime::parse_from_rfc3339(&at).is_ok_and(|t|(0..30_000).contains(&now.signed_duration_since(t).num_milliseconds())){
   db.execute("UPDATE samples SET at=?1,five_hour=?2,weekly=?3,five_reset=?4,weekly_reset=?5 WHERE id=?6",
    params![now.to_rfc3339(),five,weekly,f_reset,w_reset,id]).map_err(|e|e.to_string())?;return Ok(());
  }
 }
 db.execute("INSERT INTO samples(at,five_hour,weekly,five_reset,weekly_reset) VALUES(?1,?2,?3,?4,?5)",
  params![now.to_rfc3339(),five,weekly,f_reset,w_reset]).map_err(|e|e.to_string())?;Ok(())
}
pub fn event(db:&Connection,kind:&str,detail:&str)->Result<(),String>{
 let duplicate:Option<(String,String)>=db.query_row("SELECT at,detail FROM events WHERE kind=?1 ORDER BY id DESC LIMIT 1",
  params![kind],|r|Ok((r.get(0)?,r.get(1)?))).ok();
 if let Some((at,old))=duplicate{
  if old==detail&&chrono::DateTime::parse_from_rfc3339(&at).is_ok_and(|t|Utc::now().signed_duration_since(t).num_seconds().abs()<120){return Ok(());}
 }
 db.execute("INSERT INTO events(at,kind,detail) VALUES(?1,?2,?3)",
  params![Utc::now().to_rfc3339(),kind,detail]).map_err(|e|e.to_string())?;Ok(())
}
pub fn cleanup(db:&Connection,days:i64)->Result<(),String>{
 let cutoff=(Utc::now()-chrono::Duration::days(days)).to_rfc3339();
 db.execute("DELETE FROM samples WHERE at < ?1",params![cutoff]).map_err(|e|e.to_string())?;
 db.execute("DELETE FROM events WHERE at < ?1",params![cutoff]).map_err(|e|e.to_string())?;Ok(())
}
pub fn history(db:&Connection)->Result<Vec<serde_json::Value>,String>{
 let mut stmt=db.prepare("SELECT at,five_hour,weekly,five_reset,weekly_reset,primary_confirmed FROM samples ORDER BY julianday(at) DESC,id DESC").map_err(|e|e.to_string())?;
 let rows=stmt.query_map([],|r|Ok(serde_json::json!({
  "at":r.get::<_,String>(0)?,"five_hour":r.get::<_,Option<f64>>(1)?,"weekly":r.get::<_,Option<f64>>(2)?,
  "five_reset":r.get::<_,Option<String>>(3)?,"weekly_reset":r.get::<_,Option<String>>(4)?,"primary_confirmed":r.get::<_,Option<bool>>(5)?
 }))).map_err(|e|e.to_string())?;
 let mut out=Vec::new();for row in rows{out.push(row.map_err(|e|e.to_string())?);}out.reverse();Ok(out)
}
// Change the label of a weekly quota recovery only when a confirmed public
// reset happened near the observed drop. Do not overwrite unrelated events.
pub fn reconcile_global_resets(db:&Connection,verified:&[i64])->Result<usize,String>{
 let mut stmt=db.prepare("SELECT id,at FROM events WHERE kind='unexpected_reset'").map_err(|e|e.to_string())?;
 let rows=stmt.query_map([],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?)))
  .map_err(|e|e.to_string())?;
 let mut ids=Vec::new();
 for item in rows{
  let (id,at)=item.map_err(|e|e.to_string())?;
  let Some(observed)=chrono::DateTime::parse_from_rfc3339(&at).ok().map(|t|t.timestamp())else{continue};
  // The account's polling interval delays local detection by minutes.
  // Allow 15m preceding an announcement and at most 3h propagation lag.
  if verified.iter().any(|reset|(-900..=10800).contains(&(observed-reset))){ids.push(id);}
 }
 drop(stmt);
 for id in &ids{
  db.execute("UPDATE events SET kind='global_reset',detail='Global Reset（公開紀錄確認 · codex-reset.com）' WHERE id=?1 AND kind='unexpected_reset'",params![id])
   .map_err(|e|e.to_string())?;
 }
 Ok(ids.len())
}
/// Materialize precise public timeline markers, independent of delayed quota polls.
pub fn record_public_global_resets(db:&Connection,verified:&[i64],retention_days:i64)->Result<(),String>{
 let min=Utc::now().timestamp()-retention_days.clamp(1,3650)*86400;
 let max=Utc::now().timestamp();
 for reset in verified.iter().filter(|t|**t>=min&&**t<=max){
  let Some(at)=chrono::DateTime::from_timestamp(*reset,0).map(|v|v.to_rfc3339())else{continue};
  db.execute("INSERT INTO events(at,kind,detail) SELECT ?1,'global_reset',?2 WHERE NOT EXISTS(SELECT 1 FROM events WHERE julianday(at)=julianday(?1) AND kind='global_reset' AND detail=?2)",
   params![at,"Global Reset（公開紀錄時間 · codex-reset.com）"]).map_err(|e|e.to_string())?;
 }
 Ok(())
}
/// Keep one materialized marker per known credit. Confirmed consumption wins
/// over a previously inferred deadline if a disconnected peer later reports it.
pub fn record_credit_marks(db:&Connection,credits:&crate::api::Credits)->Result<(),String>{
 for r in &credits.retired{
  use sha2::{Digest,Sha256};
  let hash=Sha256::digest(r.id.as_bytes());
  let key=format!("banked_credit_marker_v1:{}",hash.iter().map(|b|format!("{b:02x}")).collect::<String>());
  let kind=if r.kind=="used"{"banked_reset"}else{"banked_expired"};
  let next=serde_json::json!({"at":r.at,"kind":kind});
  let old=get_cached::<serde_json::Value>(db,&key);
  if old.as_ref().is_some_and(|v|v["at"]==next["at"]&&v["kind"]==next["kind"]){continue}
  if let Some((id,at))=old.as_ref().and_then(|v|Some((v["row"].as_i64()?,v["at"].as_str()?))){
   // Only our own previous inferred marker may be superseded; SQLite can reuse
   // row IDs after retention pruning, so verify the original timestamp too.
   db.execute("DELETE FROM events WHERE id=?1 AND at=?2 AND kind='banked_expired' AND detail LIKE 'Banked Reset 到期（最後觀測%'",
      params![id,at]).map_err(|e|e.to_string())?;
  }
  let label=if r.kind=="used"{format!("Banked Reset 已使用（OpenAI 確認 · {}）",r.source)}
      else{"Banked Reset 到期（最後觀測可用；未確認是否另處使用）".into()};
  db.execute("INSERT INTO events(at,kind,detail) VALUES(?1,?2,?3)",params![r.at,kind,label]).map_err(|e|e.to_string())?;
  let mut marker=next;marker["row"]=serde_json::json!(db.last_insert_rowid());
  save_cached(db,&key,&marker)?;
 }
 Ok(())
}
pub fn events(db:&Connection)->Result<Vec<serde_json::Value>,String>{
 let mut stmt=db.prepare("SELECT at,kind,detail FROM events ORDER BY julianday(at) DESC,id DESC").map_err(|e|e.to_string())?;
 let rows=stmt.query_map([],|r|Ok(serde_json::json!({"at":r.get::<_,String>(0)?,"kind":r.get::<_,String>(1)?,"detail":r.get::<_,String>(2)?})))
  .map_err(|e|e.to_string())?;
 let mut out=Vec::new();for row in rows{out.push(row.map_err(|e|e.to_string())?);}Ok(out)
}
#[cfg(test)]mod tests{
 use super::*;
 #[test]fn pending_reset_and_chain_state_survive_database_reopen(){
  let path=std::env::temp_dir().join(format!("codexcredits-schedule-{}.sqlite3",uuid::Uuid::new_v4()));
  let now=1_800_000_000_i64;
  let expected=crate::engine::PendingVerification{at:now+120,
   expected_reset:now+5*3600,auto_count:2,from_recovery:false,resume_date:None};
  {
   let db=open(&path).unwrap();
   set_meta(&db,"chain_remaining_v1",Some("2")).unwrap();
   set_meta(&db,"chain_reset_v1",Some(&(now+3600).to_string())).unwrap();
   save_cached(&db,"five_pending_verification_v1",&expected).unwrap();
  }
  {
   let db=open(&path).unwrap();
   let restored:crate::engine::PendingVerification=
    get_cached(&db,"five_pending_verification_v1").unwrap();
   assert_eq!(restored,expected);
   let chain_count=get_meta(&db,"chain_remaining_v1").unwrap().parse::<u8>().unwrap();
   assert_eq!(chain_count,2);
   let mut settings=crate::schedule::Settings::default();
   settings.mode=crate::schedule::Mode::Custom;
   let engine=crate::engine::Engine{chain_remaining:chain_count,
    chain_reset:get_meta(&db,"chain_reset_v1").and_then(|x|x.parse().ok()),
    pending:Some(restored),..Default::default()};
   let next=crate::engine::next_event(&settings,None,&engine,now).unwrap();
   assert_eq!(next.kind,crate::engine::Kind::Verify);
   assert_eq!(next.at,now+120);
  }
  let _=std::fs::remove_file(path);
 }
 #[test]fn previous_sample_restores_quota_before_first_online_refresh(){
  let path=std::env::temp_dir().join(format!("codexcredits-restore-{}.sqlite3",uuid::Uuid::new_v4()));
  let db=open(&path).unwrap();
  assert!(restore_usage(&db).is_none());
  add_sample(&db,Some(24.),Some(41.),None,Some("2026-11-12T00:00:00Z")).unwrap();
  let previous=restore_usage(&db).unwrap();
  assert_eq!(previous.five_hour,Some(24.));
  assert_eq!(previous.weekly,Some(41.));
  assert!(!previous.primary_confirmed);
  assert!(!previous.allowed);
  let mut exact=previous.clone();exact.plan="plus".into();exact.allowed=true;
  save_cached(&db,"last_usage",&exact).unwrap();
  assert_eq!(restore_usage(&db).unwrap().plan,"plus");
  drop(db);let _=std::fs::remove_file(path);
 }
 #[test]fn persisted_history_survives_reopening_database(){
  let path=std::env::temp_dir().join(format!("codexcredits-history-test-{}.sqlite3",uuid::Uuid::new_v4()));
  {
   let db=open(&path).unwrap();
   add_sample(&db,Some(37.),Some(56.),Some("2026-10-18T00:00:00Z"),None).unwrap();
   event(&db,"restart","本機歷程需在重新啟動後保留").unwrap();
  }
  {
   let db=open(&path).unwrap();
   let rows=history(&db).unwrap();
   let logs=events(&db).unwrap();
   assert_eq!(rows.len(),1);
   assert_eq!(rows[0]["five_hour"],37.0);
   assert_eq!(logs.len(),1);
   assert_eq!(logs[0]["kind"],"restart");
  }
  let _=std::fs::remove_file(path);
 }
 #[test]fn retained_old_samples_and_events_are_not_hidden_by_display_limits(){
  let db=Connection::open_in_memory().unwrap();
  db.execute_batch("CREATE TABLE samples(id INTEGER PRIMARY KEY,at TEXT,five_hour REAL,weekly REAL,five_reset TEXT,weekly_reset TEXT,primary_confirmed INTEGER);CREATE TABLE events(id INTEGER PRIMARY KEY,at TEXT,kind TEXT,detail TEXT);").unwrap();
  for i in 0..1601{
   db.execute("INSERT INTO samples(at,five_hour) VALUES(?1,?2)",params!["2026-12-15T00:00:00Z",i as f64]).unwrap();
  }
  for i in 0..75{db.execute("INSERT INTO events(at,kind,detail) VALUES(?1,'trigger',?2)",params!["2026-12-15T00:00:00Z",i.to_string()]).unwrap();}
  assert_eq!(history(&db).unwrap().len(),1601);
  assert_eq!(events(&db).unwrap().len(),75);
 }
 #[test]fn history_is_chronological_not_insertion_order(){
  let db=Connection::open_in_memory().unwrap();
  db.execute_batch("CREATE TABLE samples(id INTEGER PRIMARY KEY,at TEXT,five_hour REAL,weekly REAL,five_reset TEXT,weekly_reset TEXT,primary_confirmed INTEGER);").unwrap();
  db.execute("INSERT INTO samples(at,five_hour) VALUES(?1,?2)",params!["2026-10-22T16:00:00+00:00",30.]).unwrap();
  db.execute("INSERT INTO samples(at,five_hour) VALUES(?1,?2)",params!["2026-10-22T15:00:00+00:00",20.]).unwrap();
  let rows=history(&db).unwrap();
  assert_eq!(rows[0]["five_hour"],20.);
  assert_eq!(rows[1]["five_hour"],30.);
 }
 #[test]fn roundtrip(){
  let db=Connection::open_in_memory().unwrap();
  db.execute_batch("CREATE TABLE kv(key TEXT PRIMARY KEY,value TEXT NOT NULL);CREATE TABLE samples(id INTEGER PRIMARY KEY,at TEXT,five_hour REAL,weekly REAL,five_reset TEXT,weekly_reset TEXT,primary_confirmed INTEGER);CREATE TABLE events(id INTEGER PRIMARY KEY,at TEXT,kind TEXT,detail TEXT);").unwrap();
  let s=get_settings(&db);save_settings(&db,&s).unwrap();assert_eq!(get_settings(&db).sampling_minutes,10);
  add_sample(&db,Some(27.),Some(45.),None,None).unwrap();assert_eq!(history(&db).unwrap().len(),1);
  event(&db,"test","測試").unwrap();assert_eq!(events(&db).unwrap().len(),1);
  set_meta(&db,"banked_armed",Some("credit-test")).unwrap();assert_eq!(get_meta(&db,"banked_armed"),Some("credit-test".into()));
  set_meta(&db,"banked_armed",None).unwrap();assert_eq!(get_meta(&db,"banked_armed"),None);
 }
 #[test]fn precise_global_marker_is_idempotent_and_not_poll_time(){
  let db=Connection::open_in_memory().unwrap();
  db.execute_batch("CREATE TABLE events(id INTEGER PRIMARY KEY,at TEXT,kind TEXT,detail TEXT);").unwrap();
  let t=Utc::now().timestamp()-61;
  record_public_global_resets(&db,&[t,t],8).unwrap();
  record_public_global_resets(&db,&[t],8).unwrap();
  let rows=events(&db).unwrap();
  assert_eq!(rows.len(),1);
  assert_eq!(crate::api::stamp(rows[0]["at"].as_str().unwrap()),t*1000);
  assert!(rows[0]["detail"].as_str().unwrap().contains("公開紀錄時間"));
 }
 #[test]fn inferred_expiry_is_replaced_by_exact_confirmed_use(){
  let db=Connection::open_in_memory().unwrap();
  db.execute_batch("CREATE TABLE kv(key TEXT PRIMARY KEY,value TEXT);CREATE TABLE events(id INTEGER PRIMARY KEY,at TEXT,kind TEXT,detail TEXT);").unwrap();
  let now=Utc::now();let expiry=now.to_rfc3339();
  let mut state=crate::api::Credits{retired:vec![crate::api::RetiredCredit{id:"x".into(),expires_at:expiry.clone(),at:expiry,kind:"expired".into(),source:"deadline".into()}],..Default::default()};
  record_credit_marks(&db,&state).unwrap();record_credit_marks(&db,&state).unwrap();
  assert_eq!(events(&db).unwrap().len(),1);
  state.retired[0].kind="used".into();state.retired[0].source="desktop".into();
  state.retired[0].at=(now-chrono::Duration::minutes(2)).to_rfc3339();
  record_credit_marks(&db,&state).unwrap();record_credit_marks(&db,&state).unwrap();
  let rows=events(&db).unwrap();assert_eq!(rows.len(),1);assert_eq!(rows[0]["kind"],"banked_reset");
 }
 #[test]fn global_reset_backfills_only_verified_nearby_events(){
  let db=Connection::open_in_memory().unwrap();
  db.execute_batch("CREATE TABLE events(id INTEGER PRIMARY KEY,at TEXT,kind TEXT,detail TEXT);").unwrap();
  db.execute("INSERT INTO events(at,kind,detail) VALUES(?1,'unexpected_reset','suspect')",
   params!["2026-10-28T06:47:00Z"]).unwrap();
  db.execute("INSERT INTO events(at,kind,detail) VALUES(?1,'unexpected_reset','older')",
   params!["2026-10-18T06:47:00Z"]).unwrap();
  let verified=chrono::DateTime::parse_from_rfc3339("2026-10-28T06:35:38Z").unwrap().timestamp();
  assert_eq!(reconcile_global_resets(&db,&[verified]).unwrap(),1);
  let kinds:Vec<String>={
   let mut stmt=db.prepare("SELECT kind FROM events ORDER BY id").unwrap();
   stmt.query_map([],|r|r.get(0)).unwrap().map(Result::unwrap).collect()
  };
  assert_eq!(kinds,vec!["global_reset","unexpected_reset"]);
  assert_eq!(reconcile_global_resets(&db,&[verified]).unwrap(),0);
 }

}
