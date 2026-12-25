//! Account-bound, end-to-end encrypted desktop coordination (advisory priority).
//! The relay never receives OpenAI credentials or account identifiers.
use super::{api, engine, now, oauth, storage, State};
use aes_gcm::{aead::{Aead, KeyInit}, Aes256Gcm, Nonce};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use hmac::{Hmac, Mac};
use rand::{rngs::OsRng, RngCore};
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest,Sha256};

#[derive(Clone,Serialize,Deserialize)]
struct Config { endpoint:String, room:String, device:String, #[serde(default)] account_tag:String }
struct Keys { auth:String, room:String, data:[u8;32] }
#[derive(Clone,Serialize)]
pub struct Status {
    enabled:bool, endpoint:String, paired:bool, role:String,
    leader:Option<String>, updated_at:Option<i64>, error:Option<String>, version:String,
}
impl Default for Status {
    fn default()->Self{Self{enabled:false,endpoint:String::new(),paired:false,role:"disabled".into(),leader:None,updated_at:None,error:None,version:env!("CARGO_PKG_VERSION").into()}}
}
#[derive(Default)]
pub struct Runtime {
    status:Status, room:Option<String>, epoch:Option<i64>, snapshot_version:i64,
    last_snapshot:Option<Value>, fresh_sample:bool, grace_deadline:Option<i64>,
}
const KEY:&str="device-sync-pairing-v1";
const META:&str="device_sync_config_v1";
fn secret()->Result<keyring::Entry,String>{keyring::Entry::new("CodexCredits",KEY).map_err(|_|"無法開啟同步憑證庫".into())}
fn hex(b:&[u8])->String{b.iter().map(|v|format!("{v:02x}")).collect()}
fn sha(v:&str)->[u8;32]{Sha256::digest(v.as_bytes()).into()}
fn account_tag(account:&str)->String{format!("local:{}",hex(&sha(&format!("CodexCredits local owner v1\0{account}"))))}
impl Keys {
    fn derive(account:&str,code:&str)->Self{
        let code=code.to_ascii_lowercase();
        Self {auth:hex(&sha(&format!("CodexCredits sync v1 auth\0{code}"))),
            room:hex(&sha(&format!("CodexCredits sync v1 room\0{account}\0{code}"))),
            data:sha(&format!("CodexCredits sync v1 data\0{account}\0{code}"))}
    }
    fn id(&self,value:&str)->String{
        let mut mac=<Hmac<Sha256> as Mac>::new_from_slice(&self.data).expect("HMAC key");
        mac.update(value.as_bytes());hex(&mac.finalize().into_bytes())
    }
    fn seal(&self,value:&Value)->Result<String,String>{
        let cipher=Aes256Gcm::new_from_slice(&self.data).map_err(|_|"同步加密失敗")?;
        let mut nonce=[0;12];OsRng.fill_bytes(&mut nonce);
        let plain=serde_json::to_vec(value).map_err(|_|"同步格式錯誤")?;
        let bytes=cipher.encrypt(Nonce::from_slice(&nonce),plain.as_ref()).map_err(|_|"同步加密失敗")?;
        let mut out=nonce.to_vec();out.extend(bytes);Ok(URL_SAFE_NO_PAD.encode(out))
    }
    fn open(&self,value:&str)->Result<Value,String>{
        let bytes=URL_SAFE_NO_PAD.decode(value).map_err(|_|"同步資料格式錯誤")?;
        if bytes.len()<28{return Err("同步資料太短".into())}
        let cipher=Aes256Gcm::new_from_slice(&self.data).map_err(|_|"同步解密失敗")?;
        let plain=cipher.decrypt(Nonce::from_slice(&bytes[..12]),&bytes[12..]).map_err(|_|"同步資料驗證失敗")?;
        serde_json::from_slice(&plain).map_err(|_|"同步資料格式錯誤".into())
    }
}
fn checked_url(endpoint:&str)->Result<String,String>{
    let url=url::Url::parse(endpoint.trim()).map_err(|_|"同步網址錯誤")?;
    if url.scheme()!="https"||url.host_str().is_none()||!url.username().is_empty()||url.password().is_some()||url.query().is_some()||url.fragment().is_some(){return Err("同步網址必須是 HTTPS，且不可包含憑證或參數".into());}
    Ok(url.as_str().trim_end_matches('/').to_owned())
}
fn config(s:&State)->Option<Config>{storage::get_cached(&s.db.lock().unwrap(),META)}
pub fn enabled(s:&State)->bool{config(s).is_some()}
pub fn status(s:&State)->Status{
    let cfg=config(s);
    let mut st=s.sync.lock().unwrap().status.clone();
    if let Some(c)=cfg {
        st.enabled=true;st.endpoint=c.endpoint;
        st.paired=oauth::local_account_id().ok().is_some_and(|account|c.account_tag==account_tag(&account));
        if !st.paired {st.role="offline".into();st.leader=None;st.updated_at=None;st.error=None;}
        else if st.role=="disabled"{st.role="offline".into()}
    }
    else{st=Status::default()}
    st
}
pub fn invalidate(s:&State){*s.sync.lock().unwrap()=Runtime::default();}
fn session(s:&State,account:Option<&str>)->Result<(Config,Keys),String>{
    let c=config(s).ok_or("尚未設定裝置同步")?;
    let account=account.filter(|x|!x.is_empty()).ok_or("登入帳號無法確認")?;
    let code=secret()?.get_password().map_err(|_|"無法讀取同步配對碼")?;
    let key=Keys::derive(account,&code);
    if c.room!=key.room{return Err("目前帳號與同步配對帳號不同；請重新配對".into());}
    Ok((c,key))
}
pub fn owns(s:&State,account:Option<&str>)->bool{session(s,account).is_ok()}
fn owns_cached(s:&State)->bool{let room=s.sync.lock().unwrap().room.clone();config(s).is_some_and(|c|Some(c.room)==room)}
fn setup_db(db:&Connection)->Result<(),String>{
    db.execute_batch("CREATE TABLE IF NOT EXISTS sync_outbox(room TEXT NOT NULL,id TEXT NOT NULL,body TEXT NOT NULL,PRIMARY KEY(room,id));CREATE TABLE IF NOT EXISTS sync_seen(room TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(room,id));CREATE TABLE IF NOT EXISTS sync_cursor(room TEXT PRIMARY KEY,seq INTEGER NOT NULL);CREATE TABLE IF NOT EXISTS sync_provenance(kind TEXT NOT NULL,rowid_value INTEGER NOT NULL,room TEXT NOT NULL,imported INTEGER NOT NULL,PRIMARY KEY(kind,rowid_value));").map_err(|_|"同步索引初始化失敗".into())
}
fn identity(r:&Value)->Result<String,String>{
    let at=r["at"].as_i64().filter(|v|*v>0).ok_or("同步紀錄時間錯誤")?;
    match r["type"].as_str(){
      Some("sample")=>Ok(format!("sample\0{at}")),
      Some("event")=>Ok(format!("event\0{at}\0{}\0{}\0{}",r["eventType"].as_str().ok_or("同步事件格式錯誤")?,r["label"].as_str().ok_or("同步事件格式錯誤")?,r["source"].as_str().ok_or("同步事件格式錯誤")?)),
      _=>Err("同步紀錄類型錯誤".into())
    }
}
fn ms(s:&str)->Option<i64>{chrono::DateTime::parse_from_rfc3339(s).ok().map(|t|t.timestamp_millis())}
fn sec(s:&str)->Option<i64>{ms(s).map(|v|v/1000)}
fn iso(v:Option<i64>)->Option<String>{v.and_then(|x|chrono::DateTime::from_timestamp(x,0)).map(|x|x.to_rfc3339())}
fn event_record(at:i64,kind:&str,label:&str)->Value{json!({"type":"event","at":at,"eventType":kind,"label":label,"source":"desktop"})}
fn sample_record(at:i64,five:Option<f64>,weekly:Option<f64>,freset:Option<i64>,wreset:Option<i64>,confirmed:bool,banked:Option<i64>)->Value{
    json!({"type":"sample","at":at,"primaryUsed":five,"weeklyUsed":weekly,"primaryConfirmed":confirmed,"primaryReset":freset,"weeklyReset":wreset,"bankedCount":banked})
}
fn queue(db:&Connection,room:&str,key:&Keys,record:&Value)->Result<(),String>{
    let id=key.id(&identity(record)?);
    // Store only encrypted payload in the local durable outbox.
    let cipher=key.seal(record)?;
    if db.execute("INSERT OR IGNORE INTO sync_seen(room,id) VALUES(?1,?2)",params![room,id]).map_err(|_|"同步紀錄索引失敗")?==0{return Ok(())}
    db.execute("INSERT OR IGNORE INTO sync_outbox(room,id,body) VALUES(?1,?2,?3)",params![room,id,cipher]).map_err(|_|"同步待傳紀錄儲存失敗")?;
    Ok(())
}
pub fn sample(s:&State,account:Option<&str>,usage:&api::Usage)->Result<(),String>{
    if !enabled(s){return Ok(())}
    let (c,key)=session(s,account)?;
    // Session is confirmed by the official fetch that produced this sample.
    {let mut r=s.sync.lock().unwrap();r.room=Some(c.room.clone());r.fresh_sample=true;}
    let banked=s.credits.lock().unwrap().as_ref().map(|v|v.count);
    let r=sample_record(ms(&usage.checked_at).unwrap_or(now()*1000),usage.five_hour,usage.weekly,
        usage.five_reset.as_deref().and_then(sec),usage.weekly_reset.as_deref().and_then(sec),usage.primary_confirmed,banked);
    let db=s.db.lock().unwrap();setup_db(&db)?;
    let tx=db.unchecked_transaction().map_err(|_|"同步採樣交易失敗")?;
    tx.execute("INSERT INTO samples(at,five_hour,weekly,five_reset,weekly_reset) VALUES(?1,?2,?3,?4,?5)",params![usage.checked_at,usage.five_hour,usage.weekly,usage.five_reset,usage.weekly_reset]).map_err(|_|"採樣儲存失敗")?;
    let rowid=tx.last_insert_rowid();
    tx.execute("INSERT OR REPLACE INTO sync_provenance(kind,rowid_value,room,imported) VALUES('sample',?1,?2,0)",params![rowid,c.room]).map_err(|_|"同步索引失敗")?;
    queue(&tx,&c.room,&key,&r)?;
    tx.commit().map_err(|_|"同步交易失敗".into())
}
pub fn local_sample(s:&State,account:Option<&str>,usage:&api::Usage)->Result<(),String>{
 let db=s.db.lock().unwrap();
 if account.is_none(){return storage::add_sample(&db,usage.five_hour,usage.weekly,usage.five_reset.as_deref(),usage.weekly_reset.as_deref())}
 setup_db(&db)?;
 let tx=db.unchecked_transaction().map_err(|_|"本機採樣交易失敗")?;
 tx.execute("INSERT INTO samples(at,five_hour,weekly,five_reset,weekly_reset) VALUES(?1,?2,?3,?4,?5)",params![usage.checked_at,usage.five_hour,usage.weekly,usage.five_reset,usage.weekly_reset]).map_err(|_|"採樣儲存失敗")?;
 tx.execute("INSERT OR REPLACE INTO sync_provenance(kind,rowid_value,room,imported) VALUES('sample',?1,?2,0)",params![tx.last_insert_rowid(),account_tag(account.unwrap())]).map_err(|_|"同步索引失敗")?;
 tx.commit().map_err(|_|"採樣交易失敗".into())
}
pub fn local_event(s:&State,kind:&str,label:&str){
 let db=s.db.lock().unwrap();
 let id_before=db.query_row("SELECT max(id) FROM events",[],|r|r.get::<_,Option<i64>>(0)).ok().flatten();
 if storage::event(&db,kind,label).is_err(){return}
 let id_after=db.query_row("SELECT max(id) FROM events",[],|r|r.get::<_,Option<i64>>(0)).ok().flatten();
 if id_before!=id_after{
  if let (Ok(account),Some(id))=(oauth::local_account_id(),id_after){
   if setup_db(&db).is_ok(){let _=db.execute("INSERT OR REPLACE INTO sync_provenance(kind,rowid_value,room,imported) VALUES('event',?1,?2,0)",params![id,account_tag(&account)]);}
  }
 }
}
pub fn clean_provenance(db:&Connection){
 let _=db.execute_batch("DELETE FROM sync_provenance WHERE (kind='sample' AND NOT EXISTS(SELECT 1 FROM samples WHERE id=rowid_value)) OR (kind='event' AND NOT EXISTS(SELECT 1 FROM events WHERE id=rowid_value));");
}
// Events without a freshly bound local session are not eligible for cloud sync.
// Filter error/login notifications because an upstream error can contain sensitive data.
pub fn event(s:&State,kind:&str,label:&str)->bool {
    if !matches!(kind,"scheduler"|"trigger"|"trigger_no_change"|"trigger_pending"|"banked_reset"|"banked_reminder"|"global_reset"|"unexpected_reset"){return false}
    if !owns_cached(s){return false}
    let Ok(account)=oauth::local_account_id()else{return false};
    let Ok((c,key))=session(s,Some(&account))else{return false};
    let now=chrono::Utc::now();
    let r=event_record(now.timestamp_millis(),kind,label);
    let db=s.db.lock().unwrap();
    let saved=(||->Result<(),String>{
      setup_db(&db)?;
      let tx=db.unchecked_transaction().map_err(|_|"同步事件交易失敗")?;
      let last:Option<(String,String)>=tx.query_row("SELECT at,detail FROM events WHERE kind=?1 ORDER BY id DESC LIMIT 1",params![kind],|v|Ok((v.get(0)?,v.get(1)?))).ok();
      if last.is_some_and(|(at,old)|old==label&&ms(&at).is_some_and(|at|(now.timestamp_millis()-at).abs()<120000)){return Ok(())}
      tx.execute("INSERT INTO events(at,kind,detail) VALUES(?1,?2,?3)",params![now.to_rfc3339(),kind,label]).map_err(|_|"事件儲存失敗")?;
      tx.execute("INSERT OR REPLACE INTO sync_provenance(kind,rowid_value,room,imported) VALUES('event',?1,?2,0)",params![tx.last_insert_rowid(),c.room]).map_err(|_|"同步索引失敗")?;
      queue(&tx,&c.room,&key,&r)?;
      tx.commit().map_err(|_|"同步交易失敗".into())
    })();
    saved.is_ok()
}
fn tag_legacy_history(db:&Connection,owner:&str)->Result<(),String>{
    let tx=db.unchecked_transaction().map_err(|_|"歷程交易失敗")?;
    tx.execute("INSERT OR IGNORE INTO sync_provenance(kind,rowid_value,room,imported) SELECT 'sample',id,?1,0 FROM samples",params![owner]).map_err(|_|"歷程帳號索引失敗")?;
    tx.execute("INSERT OR IGNORE INTO sync_provenance(kind,rowid_value,room,imported) SELECT 'event',id,?1,0 FROM events",params![owner]).map_err(|_|"歷程帳號索引失敗")?;
    tx.commit().map_err(|_|"歷程交易失敗".into())
}
fn history(db:&Connection,c:&Config,k:&Keys)->Result<(),String>{
    let tx=db.unchecked_transaction().map_err(|_|"歷程交易失敗")?;
    // Legacy rows can be included only by the explicit account confirmation.
    // Never re-export records imported from another device or another account.
    {
      let mut stmt=tx.prepare("SELECT id,at,five_hour,weekly,five_reset,weekly_reset FROM samples s WHERE NOT EXISTS(SELECT 1 FROM sync_provenance p WHERE p.kind='sample' AND p.rowid_value=s.id AND ((p.room!=?1 AND p.room!=?2) OR p.imported=1))").map_err(|_|"歷程讀取失敗")?;
      let rows=stmt.query_map(params![c.room,c.account_tag],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?,r.get::<_,Option<f64>>(2)?,r.get::<_,Option<f64>>(3)?,r.get::<_,Option<String>>(4)?,r.get::<_,Option<String>>(5)?))).map_err(|_|"歷程讀取失敗")?;
      for row in rows{
       let (rowid,at,five,weekly,freset,wreset)=row.map_err(|_|"歷程讀取失敗")?;
       let Some(at)=ms(&at)else{continue};
       let r=sample_record(at,five,weekly,freset.as_deref().and_then(sec),wreset.as_deref().and_then(sec),false,None);
       queue(&tx,&c.room,k,&r)?;
       tx.execute("INSERT OR IGNORE INTO sync_provenance(kind,rowid_value,room,imported) VALUES('sample',?1,?2,0)",params![rowid,c.room]).map_err(|_|"同步索引失敗")?;
      }
    }
    {
      let mut stmt=tx.prepare("SELECT id,at,kind,detail FROM events e WHERE NOT EXISTS(SELECT 1 FROM sync_provenance p WHERE p.kind='event' AND p.rowid_value=e.id AND ((p.room!=?1 AND p.room!=?2) OR p.imported=1))").map_err(|_|"歷程讀取失敗")?;
      let rows=stmt.query_map(params![c.room,c.account_tag],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?))).map_err(|_|"歷程讀取失敗")?;
      for row in rows{
       let (rowid,at,kind,label)=row.map_err(|_|"歷程讀取失敗")?;
       let Some(at)=ms(&at)else{continue};
       if matches!(kind.as_str(),"scheduler"|"trigger"|"trigger_no_change"|"trigger_pending"|"banked_reset"|"banked_reminder"|"global_reset"|"unexpected_reset"){
        queue(&tx,&c.room,k,&event_record(at,&kind,&label))?;
        tx.execute("INSERT OR IGNORE INTO sync_provenance(kind,rowid_value,room,imported) VALUES('event',?1,?2,0)",params![rowid,c.room]).map_err(|_|"同步索引失敗")?;
       }
      }
    }
    tx.commit().map_err(|_|"歷程交易失敗".into())
}
pub async fn configure(s:&State,endpoint:String,code:String,include_history:bool)->Result<Status,String>{
    let _action=s.action.lock().await;
    let _sync=s.sync_io.lock().await;
    let endpoint=checked_url(&endpoint)?;
    if code.len()!=64||!code.bytes().all(|v|v.is_ascii_hexdigit()){return Err("配對碼必須為 64 個十六進位字元".into())}
    let access={let _update=s.updating.lock().await;oauth::valid_access().await?};
    let account=access.account_id.as_deref().filter(|v|!v.is_empty()).ok_or("登入帳號無法確認")?;
    let k=Keys::derive(account,&code);
    let old=config(s);
    let previous_tag=old.as_ref().map(|v|v.account_tag.clone()).filter(|v|!v.is_empty());
    let tag=account_tag(account);
    // A different verified login may reuse the same service code, but never
    // the previous room, device identity, or history provenance.
    if old.as_ref().is_some_and(|v|v.account_tag==tag&&(v.room!=k.room||v.endpoint!=endpoint)){return Err("請先停用原同步，再重新配對".into())}
    let c=Config {endpoint,room:k.room.clone(),account_tag:tag,device:old.filter(|v|v.room==k.room).map(|v|v.device).unwrap_or_else(||uuid::Uuid::new_v4().to_string())};
    // Validate relay/secret before changing any persisted settings.
    let response=post(&c,&k,"exchange",json!({"after":0,"records":[]})).await?;
    if !response["cursor"].is_i64(){return Err("同步伺服器回應不正確".into())}
    secret()?.set_password(&code.to_ascii_lowercase()).map_err(|_|"無法儲存配對碼")?;
    {
      let db=s.db.lock().unwrap();
      setup_db(&db)?;
      // Existing unscoped rows are never reassigned to a later account.
      let owner=previous_tag.as_deref().unwrap_or(&c.account_tag);
      tag_legacy_history(&db,owner)?;
      if include_history {history(&db,&c,&k)?;}
      storage::save_cached(&db,META,&c)?;
    }
    invalidate(s);
    drop(_sync);
    exchange(s).await?;
    if leader(s){
      // Fresh account observation is required before publishing an initial snapshot.
      let _=super::refresh_internal(s,true).await;
      let _=exchange(s).await;
    }
    Ok(status(s))
}
pub async fn disable(s:&State)->Result<Status,String> {
    let _action=s.action.lock().await;
    let _sync=s.sync_io.lock().await;
    storage::set_meta(&s.db.lock().unwrap(),META,None)?;
    let _=secret()?.delete_credential();invalidate(s);Ok(status(s))
}
async fn post(c:&Config,k:&Keys,path:&str,mut body:Value)->Result<Value,String>{
    body["room"]=json!(c.room);body["device"]=json!(c.device);body["platform"]=json!("desktop");
    let client=reqwest::Client::builder().timeout(std::time::Duration::from_secs(12)).redirect(reqwest::redirect::Policy::none()).build().map_err(|_|"同步連線無法建立")?;
    let res=client.post(format!("{}/v1/{path}",c.endpoint)).bearer_auth(&k.auth).json(&body).send().await.map_err(|_|"同步連線失敗")?;
    if !res.status().is_success(){return Err(format!("同步服務 HTTP {}",res.status().as_u16()))}
    res.json().await.map_err(|_|"同步回應格式錯誤".into())
}
fn portable(s:&State)->Value{
    let (usage,credits)=(s.usage.lock().unwrap().clone(),s.credits.lock().unwrap().clone());
    let settings=s.settings.lock().unwrap().clone();
    let armed=s.armed.lock().unwrap().clone();
    let e=s.engine.lock().unwrap();
    json!({"usage":usage,"credits":credits,"scheduler":{"chain_count":e.chain_remaining,"chain_reset":e.chain_reset,"chain_retry_at":e.chain_retry_at,
      "pending":e.pending,"recovery":e.recovery,"recovery_done_anchor":e.recovery_done_anchor,"resume_done_date":e.resume_done_date,"resume_retry_at":e.resume_retry_at,
      "plan":{"mode":settings.mode,"missed_anchor_policy":settings.missed_anchor_policy,"rules":settings.rules,"overrides":settings.overrides},"armed_credit_id":armed}})
}
fn apply_snapshot(s:&State,v:&Value,takeover:bool)->Result<(),String>{
    if let Ok(usage)=serde_json::from_value::<api::Usage>(v["usage"].clone()){
      let old=s.usage.lock().unwrap().clone();
      if old.as_ref().and_then(|u|ms(&u.checked_at)).unwrap_or(0)<ms(&usage.checked_at).unwrap_or(0){
        *s.usage.lock().unwrap()=Some(usage.clone());
        storage::save_cached(&s.db.lock().unwrap(),"last_usage",&usage)?;
        if let Ok(credit)=serde_json::from_value::<api::Credits>(v["credits"].clone()){*s.credits.lock().unwrap()=Some(credit.clone());storage::save_cached(&s.db.lock().unwrap(),"last_credits",&credit)?;}
      }
    }
    if takeover && v["scheduler"].is_object(){
      let p=&v["scheduler"];
      if let Some(plan)=p["plan"].as_object(){
        let mut settings=serde_json::to_value(s.settings.lock().unwrap().clone()).map_err(|_|"排程格式錯誤")?;
        for field in ["mode","missed_anchor_policy","rules","overrides"]{if let Some(v)=plan.get(field){settings[field]=v.clone();}}
        if let Ok(settings)=serde_json::from_value::<crate::schedule::Settings>(settings){if settings.valid(){storage::save_settings(&s.db.lock().unwrap(),&settings)?;*s.settings.lock().unwrap()=settings;}}
      }
      if let Some(armed)=p.get("armed_credit_id"){
       let id=armed.as_str().map(str::to_owned);storage::set_meta(&s.db.lock().unwrap(),"banked_armed",id.as_deref())?;*s.armed.lock().unwrap()=id;
      }
      let mut e=s.engine.lock().unwrap();
      e.chain_remaining=p["chain_count"].as_u64().unwrap_or(0).min(6) as u8;
      e.chain_reset=p["chain_reset"].as_i64();e.chain_retry_at=p["chain_retry_at"].as_i64();
      if e.pending.is_none(){e.pending=serde_json::from_value(p["pending"].clone()).ok();}
      e.recovery=serde_json::from_value(p["recovery"].clone()).ok();
      e.recovery_done_anchor=p["recovery_done_anchor"].as_i64().unwrap_or(0);
      e.resume_done_date=serde_json::from_value(p["resume_done_date"].clone()).ok();e.resume_retry_at=p["resume_retry_at"].as_i64();
      drop(e);super::replan(s);
    }
    Ok(())
}
fn unresolved(action:&Value)->bool{action.is_object()&&!matches!(action["status"].as_str(),Some("confirmed"|"not_sent"))}
fn apply_records(db:&Connection,c:&Config,k:&Keys,records:&[Value],cursor:i64,outgoing:&[Value])->Result<(),String>{
    let tx=db.unchecked_transaction().map_err(|_|"同步歷程交易失敗")?;
    for envelope in records{
      let id=envelope["id"].as_str().ok_or("同步紀錄 ID 錯誤")?;
      let record=k.open(envelope["cipher"].as_str().ok_or("同步紀錄格式錯誤")?)?;
      if k.id(&identity(&record)?)!=id{return Err("同步紀錄驗證失敗".into())}
      if tx.execute("INSERT OR IGNORE INTO sync_seen(room,id) VALUES(?1,?2)",params![c.room,id]).map_err(|_|"同步紀錄索引失敗")?==0{continue}
      let at=chrono::DateTime::from_timestamp_millis(record["at"].as_i64().ok_or("同步紀錄時間錯誤")?).ok_or("同步紀錄時間錯誤")?.to_rfc3339();
      if record["type"]=="sample"{
        tx.execute("INSERT INTO samples(at,five_hour,weekly,five_reset,weekly_reset) VALUES(?1,?2,?3,?4,?5)",params![at,record["primaryUsed"].as_f64(),record["weeklyUsed"].as_f64(),iso(record["primaryReset"].as_i64()),iso(record["weeklyReset"].as_i64())]).map_err(|_|"同步採樣寫入失敗")?;
      }else{
        tx.execute("INSERT INTO events(at,kind,detail) VALUES(?1,?2,?3)",params![at,record["eventType"].as_str(),record["label"].as_str()]).map_err(|_|"同步事件寫入失敗")?;
      }
      tx.execute("INSERT OR REPLACE INTO sync_provenance(kind,rowid_value,room,imported) VALUES(?1,?2,?3,1)",params![record["type"].as_str(),tx.last_insert_rowid(),c.room]).map_err(|_|"同步索引失敗")?;
    }
    for record in outgoing{tx.execute("DELETE FROM sync_outbox WHERE room=?1 AND id=?2",params![c.room,record["id"].as_str()]).map_err(|_|"同步佇列清理失敗")?;}
    tx.execute("INSERT INTO sync_cursor(room,seq) VALUES(?1,?2) ON CONFLICT(room) DO UPDATE SET seq=max(seq,excluded.seq)",params![c.room,cursor]).map_err(|_|"同步游標儲存失敗")?;
    tx.commit().map_err(|_|"同步交易失敗".into())
}
async fn exchange_inner(s:&State)->Result<bool,String>{
    let access=oauth::valid_access().await?;
    let (c,k)=session(s,access.account_id.as_deref())?;
    let (after,outgoing)={
      let db=s.db.lock().unwrap();setup_db(&db)?;
      let after=db.query_row("SELECT seq FROM sync_cursor WHERE room=?1",params![c.room],|r|r.get::<_,i64>(0)).unwrap_or(0);
      let mut stmt=db.prepare("SELECT id,body FROM sync_outbox WHERE room=?1 ORDER BY rowid LIMIT 50").map_err(|_|"同步佇列讀取失敗")?;
      let rows=stmt.query_map(params![c.room],|r|Ok(json!({"id":r.get::<_,String>(0)?,"cipher":r.get::<_,String>(1)?}))).map_err(|_|"同步佇列讀取失敗")?;
      let out=rows.collect::<Result<Vec<_>,_>>().map_err(|_|"同步佇列讀取失敗")?;
      (after,out)
    };
    let (epoch,version,last_snapshot,owned,fresh_sample)={
      let r=s.sync.lock().unwrap();(r.epoch,r.snapshot_version,r.last_snapshot.clone(),r.room.as_deref()==Some(&c.room),r.fresh_sample)
    };
    let portable=portable(s);
    let mut body=json!({"after":after,"records":outgoing});
    if let Some(epoch)=epoch.filter(|_|owned&&fresh_sample){
      if portable["usage"].is_object()&&last_snapshot.as_ref()!=Some(&portable){
        body["snapshot"]=json!({"epoch":epoch,"version":version,"cipher":k.seal(&portable)?});
      }
    }
    let reply=post(&c,&k,"exchange",body).await?;
    let leader=reply["is_leader"].as_bool().ok_or("同步領導狀態錯誤")?;
    let epoch_new=reply["leader"]["epoch"].as_i64();
    let snapshot=reply["snapshot"].as_object();
    let version_new=snapshot.and_then(|v|v.get("version")).and_then(Value::as_i64).unwrap_or(0);
    let cursor=reply["cursor"].as_i64().ok_or("同步游標錯誤")?;
    if cursor<after{return Err("同步游標倒退".into())}
    apply_records(&s.db.lock().unwrap(),&c,&k,reply["records"].as_array().ok_or("同步紀錄格式錯誤")?,cursor,&outgoing)?;
    let takeover=leader&&(!owned||epoch!=epoch_new);
    if (takeover||version_new>version)&&snapshot.is_some(){
      let v=k.open(reply["snapshot"]["cipher"].as_str().ok_or("同步狀態格式錯誤")?)?;
      apply_snapshot(s,&v,takeover||!leader)?;
    }
    {
      let mut r=s.sync.lock().unwrap();r.room=Some(c.room.clone());r.epoch=if leader{epoch_new}else{None};r.snapshot_version=version_new;
      r.last_snapshot=if takeover||reply["snapshot_accepted"]==false{None}else{Some(portable)};
      if leader{r.grace_deadline=None;}
      r.status=Status{enabled:true,endpoint:c.endpoint.clone(),paired:true,role:if leader{"leader"}else{"follower"}.into(),leader:reply["leader"]["platform"].as_str().map(str::to_owned),updated_at:Some(now()),error:None,version:env!("CARGO_PKG_VERSION").into()};
    }
    if leader && unresolved(&reply["action"]){verify_pending(s,&c,&k,&reply["action"]).await?;}
    Ok(leader)
}
pub async fn exchange(s:&State)->Result<bool,String>{
    let _guard=s.sync_io.lock().await;
    if !enabled(s){return Ok(true)}
    let _update=s.updating.lock().await;
    let result=exchange_inner(s).await;
    if let Err(e)=&result{let mut r=s.sync.lock().unwrap();r.epoch=None;r.status.role="offline".into();r.status.error=Some(e.clone());}
    result
}
pub fn leader(s:&State)->bool{
    // Offline/local mode is permitted: the relay is advisory only.
    !enabled(s)||{let r=s.sync.lock().unwrap();r.status.role!="follower"||r.status.updated_at.is_none_or(|t|now()-t>=240)}
}
pub fn may_run(s:&State)->bool{
    if leader(s){return true}
    let mut r=s.sync.lock().unwrap();
    let t=*r.grace_deadline.get_or_insert_with(||now()+60);
    if now()>=t{r.grace_deadline=None;true}else{false}
}
#[derive(Clone)]
pub struct Action {config:Config,kind:String,id:String}
pub async fn begin(s:&State,account:Option<&str>,kind:&str,manual:bool,proof:Value)->Result<Option<Action>,String>{
    if !enabled(s){return Ok(None)}
    let _guard=s.sync_io.lock().await;
    let Ok((c,k))=session(s,account)else{return Ok(None)};
    let id=k.id(&format!("{kind}\0{}\0{}",proof["credit_id"].as_str().unwrap_or(""),uuid::Uuid::new_v4()));
    let Ok(reply)=post(&c,&k,"action",json!({"op":"begin","kind":kind,"id":id,"manual":manual,"proof":k.seal(&proof)?})).await else{return Ok(None)};
    if reply["granted"]!=true{return Ok(None)}
    Ok(Some(Action{config:c,kind:kind.into(),id}))
}
pub async fn finish(s:&State,account:Option<&str>,a:Option<&Action>,status:&str)->Result<(),String>{
    let Some(a)=a else{return Ok(())};
    let _guard=s.sync_io.lock().await;
    let Ok((c,k))=session(s,account)else{return Ok(())};
    if c.room!=a.config.room{return Ok(())}
    let _=post(&c,&k,"action",json!({"op":"finish","kind":a.kind,"id":a.id,"status":status})).await;
    Ok(())
}
async fn verify_pending(s:&State,c:&Config,k:&Keys,action:&Value)->Result<(),String>{
    let Some(cipher)=action["proof"].as_str()else{return Ok(())};
    let proof=k.open(cipher)?;
    let at=proof["requested_at"].as_i64().unwrap_or(0);
    if at<=0||now()-at<120||now()-at>5*3600{return Ok(())}
    let access=oauth::valid_access().await?;
    // Do not reuse a shared/cached observation to release a durable mutation lock.
    if Keys::derive(access.account_id.as_deref().unwrap_or(""),&secret()?.get_password().map_err(|_|"同步憑證無法讀取")?).room!=c.room{return Err("同步帳號已變更".into())}
    let kind=action["kind"].as_str().unwrap_or("");
    let mut verified_reset=None;
    let confirmed=if kind=="five"{
      let q=api::fetch_usage(&access.token,access.account_id.as_deref()).await?;
      let reset=engine::reset_timestamp(q.five_reset.as_ref());
      // Positive usage or two stable official samples, with the expected new anchor.
      let prior=s.usage.lock().unwrap().clone();
      let exact=reset.zip(proof["expected_reset"].as_i64()).is_some_and(|(r,e)|(r-e).abs()<=180);
      let stable=q.primary_confirmed||super::confirmed_primary_at(&q,prior.as_ref(),None,now());
      if exact&&stable{verified_reset=reset;true}else{false}
    }else if kind=="banked"{
      // Credit absence by itself is insufficient: it may simply have expired.
      false
    }else{false};
    if !confirmed{return Ok(())}
    let reply=post(c,k,"action",json!({"op":"resolve","id":action["id"],"kind":kind,"status":"confirmed","proof":k.seal(&proof)?})).await?;
    if reply["ok"]==true&&kind=="five"{
      let mut e=s.engine.lock().unwrap();
      e.pending=None;e.chain_remaining=proof["auto_count"].as_u64().unwrap_or(0).min(6) as u8;
      e.chain_reset=verified_reset;e.chain_retry_at=None;
      if proof["from_recovery"]==true{if let Some(r)=e.recovery.take(){e.recovery_done_anchor=r.anchor_at;}}
      if let Ok(date)=serde_json::from_value(proof["resume_date"].clone()){e.resume_done_date=Some(date);e.resume_retry_at=None;}
      drop(e);super::replan(s);
    }
    Ok(())
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn encrypted_payload_roundtrip_and_account_separation(){
        let k=Keys::derive("account",&"AB".repeat(32));let other=Keys::derive("other",&"ab".repeat(32));
        let r=event_record(1000,"trigger","confirmed");let cipher=k.seal(&r).unwrap();
        assert_eq!(k.open(&cipher).unwrap(),r);assert!(other.open(&cipher).is_err());assert_ne!(k.room,other.room);assert_eq!(k.auth,other.auth);assert_ne!(cipher,k.seal(&r).unwrap());
        assert_eq!(k.id("event\01000\0trigger\0confirmed\0desktop").len(),64);
    }
    #[test]fn history_is_account_bound_and_import_is_idempotent(){
        let db=Connection::open_in_memory().unwrap();
        db.execute_batch("CREATE TABLE samples(id INTEGER PRIMARY KEY,at TEXT,five_hour REAL,weekly REAL,five_reset TEXT,weekly_reset TEXT);CREATE TABLE events(id INTEGER PRIMARY KEY,at TEXT,kind TEXT,detail TEXT);").unwrap();
        setup_db(&db).unwrap();
        let k=Keys::derive("one",&"ab".repeat(32));let other=Keys::derive("two",&"ab".repeat(32));
        let c=Config{endpoint:"https://example.com".into(),room:k.room.clone(),device:"desktop1".into(),account_tag:account_tag("one")};
        let record=sample_record(1_800_000_000_000,Some(15.),Some(25.),None,None,true,Some(1));
        let id=k.id(&identity(&record).unwrap());let envelope=json!({"id":id,"cipher":k.seal(&record).unwrap(),"seq":1});
        apply_records(&db,&c,&k,&[envelope.clone()],1,&[]).unwrap();
        apply_records(&db,&c,&k,&[envelope],1,&[]).unwrap();
        assert_eq!(db.query_row("SELECT count(*) FROM samples",[],|r|r.get::<_,i64>(0)).unwrap(),1);
        // Imported record and known history from a different account never upload, even with include-history.
        db.execute("INSERT INTO samples(at,five_hour) VALUES('2026-12-20T00:00:00Z',3)",[]).unwrap();
        db.execute("INSERT INTO sync_provenance(kind,rowid_value,room,imported) VALUES('sample',?1,?2,0)",params![db.last_insert_rowid(),other.room]).unwrap();
        db.execute("INSERT INTO samples(at,five_hour) VALUES('2026-12-21T00:00:00Z',7)",[]).unwrap();
        history(&db,&c,&k).unwrap();
        assert_eq!(db.query_row("SELECT count(*) FROM sync_outbox",[],|r|r.get::<_,i64>(0)).unwrap(),1);
        history(&db,&c,&k).unwrap();assert_eq!(db.query_row("SELECT count(*) FROM sync_outbox",[],|r|r.get::<_,i64>(0)).unwrap(),1);
    }
    #[test]fn same_code_different_account_does_not_export_previous_legacy_history(){
        let db=Connection::open_in_memory().unwrap();
        db.execute_batch("CREATE TABLE samples(id INTEGER PRIMARY KEY,at TEXT,five_hour REAL,weekly REAL,five_reset TEXT,weekly_reset TEXT);CREATE TABLE events(id INTEGER PRIMARY KEY,at TEXT,kind TEXT,detail TEXT);INSERT INTO samples(at,five_hour) VALUES('2026-12-20T00:00:00Z',12);").unwrap();
        setup_db(&db).unwrap();
        tag_legacy_history(&db,&account_tag("one")).unwrap();
        let k=Keys::derive("two",&"ab".repeat(32));
        let c=Config{endpoint:"https://example.com".into(),room:k.room.clone(),device:"desktop2".into(),account_tag:account_tag("two")};
        tag_legacy_history(&db,&c.account_tag).unwrap();
        history(&db,&c,&k).unwrap();
        assert_eq!(db.query_row("SELECT count(*) FROM sync_outbox",[],|r|r.get::<_,i64>(0)).unwrap(),0);
    }
    #[test]fn urls_reject_cleartext_or_credentials(){
        assert!(checked_url("http://example.com").is_err());assert!(checked_url("https://u:p@example.com/").is_err());assert!(checked_url("https://example.com?secret=x").is_err());
        assert_eq!(checked_url("https://example.com/").unwrap(),"https://example.com");
    }
}
