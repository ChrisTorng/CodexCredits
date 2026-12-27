//! Thin JNI boundary. Desktop and future Linux never compile this module.
//! Android OS services, secure storage, and the old AlarmManager scheduler remain native.
use jni::objects::{JClass,JObject,JString,JValue};

fn call(method:&str,args:&[&str])->Result<Option<String>,String>{
    let context=ndk_context::android_context();
    let vm=unsafe{jni::JavaVM::from_raw(context.vm().cast())}
        .map_err(|e|format!("JNI VM: {e}"))?;
    let mut env=vm.attach_current_thread().map_err(|e|format!("JNI attach: {e}"))?;
    // Load via application class loader; FindClass fails on native Tokio threads.
    let activity=unsafe{JObject::from_raw(context.context().cast())};
    let loader=env.call_method(&activity,"getClassLoader","()Ljava/lang/ClassLoader;",&[])
        .and_then(|v|v.l()).map_err(|e|format!("ClassLoader: {e}"))?;
    let name=env.new_string("com.christorng.androidcodextools.LegacyBridge")
        .map_err(|e|e.to_string())?;
    let class_obj=env.call_method(&loader,"loadClass","(Ljava/lang/String;)Ljava/lang/Class;",
        &[JValue::Object(&JObject::from(name))]).and_then(|v|v.l())
        .map_err(|e|format!("LegacyBridge class: {e}"))?;
    let class=JClass::from(class_obj);
    let strings=args.iter().map(|v|env.new_string(v).map(JObject::from))
        .collect::<Result<Vec<JObject>,_>>().map_err(|e|e.to_string())?;
    let mut values=vec![JValue::Object(&activity)];
    for s in &strings{values.push(JValue::Object(s));}
    let sig=format!("(Landroid/content/Context;{})Ljava/lang/String;",
        "Ljava/lang/String;".repeat(args.len()));
    // Clear pending Java exceptions before detaching the JNI thread.
    let value=match env.call_static_method(&class,method,&sig,&values)
        .and_then(|v|v.l()){
        Ok(value)=>value,
        Err(error)=>{
            let _=env.exception_clear();
            return Err(format!("Android {method}: {error}"));
        }
    };
    if value.is_null(){return Ok(None);}
    let jstring=JString::from(value);
    let output=env.get_string(&jstring).map_err(|e|e.to_string())?;
    Ok(Some(output.to_string_lossy().into_owned()))
}
pub fn export_legacy()->Result<serde_json::Value,String>{
    serde_json::from_str(&call("exportLegacy",&[])?.ok_or("無舊版資料")?)
        .map_err(|e|format!("舊版設定格式有誤: {e}"))
}
/// Exchange the authorization code using the same Android OkHttp client
/// and DNS fallback that services background scheduling.
pub fn exchange_auth_code(payload:&str)->Result<String,String>{
    call("exchangeAuthCode",&[payload])?.ok_or("Android OAuth exchange returned no response".into())
}
/// Read/refresh the Android native credential authority; no Rust token
/// refresh request may race the platform scheduler.
pub fn valid_native_session()->Result<String,String>{
    call("validNativeSession",&[])?.ok_or("Android OAuth credentials unavailable".into())
}
pub fn native_usage()->Result<String,String>{
    call("nativeUsage",&[])?.ok_or("Android native usage response missing".into())
}
pub fn native_credits()->Result<String,String>{
    call("nativeCredits",&[])?.ok_or("Android native credit response missing".into())
}
pub fn credential_get(key:&str)->Result<Option<String>,String>{call("readCredential",&[key])}
pub fn credential_put(key:&str,value:&str)->Result<(),String>{
    call("writeCredential",&[key,value]).map(|_|())
}
pub fn credential_remove(key:&str)->Result<(),String>{
    call("deleteCredential",&[key]).map(|_|())
}
pub fn sync_auth(value:&str)->Result<(),String>{call("syncAuth",&[value]).map(|_|())}
pub fn clear_auth()->Result<(),String>{call("clearAuth",&[]).map(|_|())}
pub fn open_url(value:&str)->Result<(),String>{call("openUrl",&[value]).map(|_|())}
pub fn set_ui_language(value:&str)->Result<(),String>{call("setUiLanguage",&[value]).map(|_|())}
pub fn sync_settings(value:&str)->Result<(),String>{call("syncSettings",&[value]).map(|_|())}
pub fn arm_banked(id:Option<&str>)->Result<(),String>{
    let action=id.map(|id|format!("arm:{id}")).unwrap_or_else(||"cancel".into());
    call("armBanked",&[&action]).map(|_|())
}
pub fn consume_banked(partial:bool,id:&str)->Result<bool,String>{
    Ok(call("consumeBanked",&[if partial{"true"}else{"false"},id])?.as_deref()==Some("true"))
}
pub fn banked_armed()->Result<bool,String>{
    Ok(call("bankedArmed",&[])?.as_deref()==Some("true"))
}
pub fn platform_status()->Result<serde_json::Value,String>{
    serde_json::from_str(&call("platformStatus",&[])?.ok_or("無 Android 狀態")?).map_err(|e|e.to_string())
}
pub fn open_system_settings(kind:&str)->Result<(),String>{call("openSystemSettings",&[kind]).map(|_|())}

pub fn sync_status()->Result<serde_json::Value,String>{
 serde_json::from_str(&call("syncStatus",&[])?.ok_or("同步狀態無法取得")?).map_err(|_|"同步格式錯誤".into())
}
pub fn sync_now()->Result<serde_json::Value,String>{
 serde_json::from_str(&call("syncNow",&[])?.ok_or("同步工作未完成")?).map_err(|_|"同步格式錯誤".into())
}
pub fn sync_history(value:&str)->Result<serde_json::Value,String>{
 serde_json::from_str(&call("syncHistory",&[value])?.ok_or("同步歷程處理失敗")?).map_err(|_|"同步格式錯誤".into())
}
pub fn sync_configure(value:&str)->Result<serde_json::Value,String>{
 serde_json::from_str(&call("syncConfigure",&[value])?.ok_or("同步設定失敗")?).map_err(|_|"同步格式錯誤".into())
}
pub fn sync_disable()->Result<serde_json::Value,String>{
 serde_json::from_str(&call("syncDisable",&[])?.ok_or("停用同步失敗")?).map_err(|_|"同步格式錯誤".into())
}
pub fn native_trigger()->Result<serde_json::Value,String>{
 serde_json::from_str(&call("nativeTrigger",&[])?.ok_or("觸發結果無法取得")?).map_err(|_|"觸發結果格式錯誤".into())
}
