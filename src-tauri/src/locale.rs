// Device-local presentation only. Canonical historical event text stays intact.
use std::sync::OnceLock;
type Catalog=Vec<(String,String)>;
fn catalog()->&'static Catalog{
 static CATALOG:OnceLock<Catalog>=OnceLock::new();
 CATALOG.get_or_init(||{
  let entries:std::collections::HashMap<String,String>=serde_json::from_str(include_str!("../../src/locale-en.json")).expect("bundled locale catalog");
  let mut entries:Vec<_>=entries.into_iter().filter(|(k,_)|k.chars().count()>1).collect();
  entries.sort_by(|a,b|b.0.len().cmp(&a.0.len()).then(a.0.cmp(&b.0)));entries
 })
}
#[cfg(target_os="windows")]
fn system_chinese()->bool{
 #[link(name="kernel32")]
 extern "system"{fn GetUserDefaultUILanguage()->u16;}
 unsafe {GetUserDefaultUILanguage()&0x03ff==4}
}
#[cfg(not(target_os="windows"))]
fn system_chinese()->bool{
 ["LC_ALL","LC_MESSAGES","LANG"].iter().filter_map(|k|std::env::var(k).ok()).find(|s|!s.is_empty()).is_some_and(|s|s.to_ascii_lowercase().starts_with("zh"))
}
pub fn english(pref:&str)->bool{pref=="en"||(pref=="system"&&!system_chinese())}
pub fn translate(value:&str,pref:&str)->String{
 if !english(pref){return value.replace("Global Reset","全域重置").replace("Banked Reset","預存重置").replace("Reset","重置").replace("5h","5 小時").replace("5H","5 小時").replace("1w","1 週").replace("reset=","重置時間=").replace("Job","工作")}
 let mut out=String::new();let mut rest=value;
 while !rest.is_empty(){
  if let Some((key,translation))=catalog().iter().find(|(key,_)|rest.starts_with(key)){
   if out.chars().last().is_some_and(|c|c.is_alphanumeric())&&translation.starts_with(|c:char|c.is_ascii_alphabetic()){out.push(' ');}
   out.push_str(translation);rest=&rest[key.len()..];
   if out.chars().last().is_some_and(|c|c.is_ascii_alphanumeric())&&rest.chars().next().is_some_and(|c|c.is_alphanumeric()){out.push(' ');}
  }else{let ch=rest.chars().next().unwrap();out.push(ch);rest=&rest[ch.len_utf8()..];}
 }
 // Compact numeric duration units used by the tray and expiry reminders.
 out=out.replace("天","d").replace("小時","h").replace("分鐘"," min").replace(" 後"," later").replace("（","(").replace("）",")").replace("：",": ").replace("，",", ").replace("。",". ").replace("；","; ");
 out
}
#[cfg(test)]
mod tests{
 use super::*;
 #[test]fn old_settings_default_to_system_and_new_choice_roundtrips(){
  let mut json=serde_json::to_value(crate::schedule::Settings::default()).unwrap();
  json.as_object_mut().unwrap().remove("language");
  let mut settings:crate::schedule::Settings=serde_json::from_value(json).unwrap();
  assert_eq!(settings.language,"system");
  settings.language="en".into();assert!(settings.valid());
  let roundtrip:crate::schedule::Settings=serde_json::from_str(&serde_json::to_string(&settings).unwrap()).unwrap();
  assert_eq!(roundtrip.language,"en");
  settings.language="invalid".into();assert!(!settings.valid());
 }
 #[test]fn localize_known_notifications(){
  assert_eq!(translate("Codex 排程錯誤","en"),"Codex scheduling error");
  assert_eq!(translate("Codex 排程錯誤","zh-TW"),"Codex 排程錯誤");
  assert_eq!(translate("Global Reset","zh-TW"),"全域重置");
  assert!(translate("5h 剩餘 42%","en").contains("42%"));
 }
}
