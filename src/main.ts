import {invoke} from "@tauri-apps/api/core";
import {getVersion} from "@tauri-apps/api/app";
import {listen} from "@tauri-apps/api/event";
import {isPermissionGranted,requestPermission} from "@tauri-apps/plugin-notification";
// Register only the line charts and components used by this UI.
import * as echarts from "echarts/core";
import {LineChart} from "echarts/charts";
import {GridComponent,TooltipComponent,LegendComponent,TitleComponent,MarkLineComponent,MarkAreaComponent,GraphicComponent} from "echarts/components";
import {CanvasRenderer} from "echarts/renderers";

echarts.use([LineChart,GridComponent,TooltipComponent,LegendComponent,TitleComponent,MarkLineComponent,MarkAreaComponent,GraphicComponent,CanvasRenderer]);
import {actualFiveHourWindows,observedQuotaWindows,eventConfirmedFiveHourWindows,historyScheduleGuides,interruptAtNextReset,idealSegment,idealQuotaSegment,windowBoundaries,readableBoundaries,clockLabel,FIVE_HOUR_MS,historyObservationLines} from "./chart-windows";
import {buildHistoryFeed} from "./history-feed";
import {globalResetCard,globalQuotaPlan,announcedDeadline,calendarRecentWeeks,calendarResets,type GlobalResetSummary} from "./global-reset-ui";
import {nearestCredit,activeCreditsByExpiry,compactLocalDateTime,bankedCountdown,bankedResetEligibility,bankedResetNeedsAttention,bankedQuotaLabel,quotaInteriorTicks,timelineTicks,historyFallbackTicks,weeklyBudgetGuides,quotaDeviation,deviationLabel,resetMarkers,resetHistoryEvents,weekdayTick,currentFiveHourBand} from "./credit-ui";
import {text as t,setText,setAttribute,textNode,localizeMarkup,setLocale,resolveLocale,languagePreference,locale,chartLabels,weekday,type Language} from "./locale";
import "./style.css";

type Mode="off"|"auto"|"custom";
type MissedPolicy="at_reset"|"next_slot"|"skip_today";
type Rule={id:string;enabled:boolean;days:boolean[];hour:number;minute:number;auto_count:number;start_kind?:"anchor"|"resume"};
type Override={enabled:boolean;rules:Rule[];resume_auto_count?:number|null};
type Settings={mode:Mode;missed_anchor_policy:MissedPolicy;sampling_minutes:number;retention_days:number;rules:Rule[];overrides:Record<string,Override>;ntfy_topic:string;theme:string;language?:Language;native_notify_enabled:boolean};
type Usage={five_hour:number|null;weekly:number|null;five_reset:string|null;weekly_reset:string|null;primary_confirmed:boolean;plan:string;allowed:boolean;limit_reached:boolean;checked_at:string};
type Credit={id:string;title:string;description:string;expires_at:string};
type Snapshot={settings:Settings;usage:Usage|null;credits:{count:number;available:Credit[];checked_at?:string|null}|null;global:GlobalResetSummary|null;armed:boolean;ntfy_status:string;next:{at:number;kind:string;reason:string;auto_count:number}|null;projected_busy_until?:number|null;error:string|null;signed_in:boolean;refresh_in_progress?:boolean};
type SyncStatus={enabled:boolean;endpoint:string|null;paired:boolean;role:"leader"|"follower"|"offline"|"disabled";leader:"desktop"|"android"|null;updated_at:number|null;error:string|null;version:string;leader_expires_at?:number|null;uploaded?:number;downloaded?:number;backlog?:number;has_more?:boolean;history_complete?:boolean};
type Sample={at:string;five_hour:number|null;weekly:number|null;five_reset:string|null;weekly_reset:string|null;primary_confirmed?:boolean|null};
type Event={at:string;kind:string;detail:string};
const $=(id:string)=>document.getElementById(id)!;
const app=$("app");
let language:Language="system";
try{language=languagePreference(localStorage.getItem("codexcredits-language"));}catch{}
setLocale(resolveLocale(language,navigator.language),app);
const appIcon=new URL("../src-tauri/icons/brand.svg",import.meta.url).href;
const tabIcon=(path:string)=>'<svg class="tab-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'+path+'</svg>';
const icons={
 status:tabIcon('<path d="M3 14h4l3-8 4 13 3-5h4"/>'),
 history:tabIcon('<path d="M4 19h16M7 15V9m5 6V4m5 11V7"/>'),
 schedule:tabIcon('<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>'),
 settings:tabIcon('<path d="M4 7h16M4 17h16"/><circle cx="9" cy="7" r="2.5" fill="var(--card)"/><circle cx="15" cy="17" r="2.5" fill="var(--card)"/>')
};
(app.innerHTML=[
`<header class="app-header"><img class="brand-icon" src="${appIcon}" alt=""><h1>Codex Credits</h1></header>`,
`<nav class="tabs" aria-label="功能選單" role="tablist"><button class="tab narrow-tab active" data-tab="status" role="tab" aria-controls="page-status">${icons.status}狀態</button><button class="tab narrow-tab" data-tab="history" role="tab" aria-controls="page-history">${icons.history}歷程</button><button class="tab narrow-tab" data-tab="schedule" role="tab" aria-controls="page-schedule">${icons.schedule}排程</button><button class="tab narrow-tab" data-tab="settings" role="tab" aria-controls="page-settings">${icons.settings}設定</button><button class="tab wide-tab active" data-group="usage" role="tab">${icons.status}狀態與歷程</button><button class="tab wide-tab" data-group="planning" role="tab">${icons.schedule}排程與設定</button></nav>`,
'<div class="content">',
'<main class="page visible" id="page-status">',
'<p id="account" class="account" role="status" hidden></p>',
'<p id="home-sync-status" class="sync-summary" role="status" aria-live="polite">跨裝置同步：確認中…</p>',
'<section class="card quota"><div class="card-title"><strong>5 小時</strong><div class="quota-values"><span id="primary-deviation" class="quota-deviation" title="與理想剩餘額度相減（百分點）"></span><strong id="primary-percent">—</strong></div></div><div class="primary-plot"><div class="quota-chart" id="primary-chart"></div><button id="trigger" class="primary-start primary" title="以最小 Codex 請求開始 5 小時用量視窗" hidden>開始 5h</button></div><div class="chart-readout" id="primary-chart-readout" aria-live="off"></div></section>',
'<section class="card quota weekly-quota"><div class="card-title"><strong><span id="weekly-title">週用量</span> <small class="weekly-grid-note" title="依實測估計，非官方固定額度">15.6%/格</small></strong><div class="quota-values"><span id="weekly-deviation" class="quota-deviation" title="與理想剩餘額度相減（百分點）"></span><strong id="weekly-percent">—</strong></div></div><div class="quota-chart" id="weekly-chart"></div><div class="chart-readout" id="weekly-chart-readout" aria-live="off"></div></section>',
'<section class="card compact"><h2>下一次排程</h2><p id="status-next">尚未排程</p></section>',
'<p id="trigger-preview" class="note">請先登入</p>',
'<div class="button-row"><button id="check" class="action">更新狀態</button></div>',
'<section class="card banked" id="banked-card"><div class="card-title"><strong id="reset-title">Banked Reset</strong><button id="reset-action" class="banked-button">Banked Reset</button></div><div id="reset-expiry" class="meta"></div></section>',
'<section class="card compact global-reset-card"><button id="calendar-toggle" class="global-reset-line" type="button" aria-expanded="false" aria-controls="reset-calendar"><strong>Global Reset</strong><span id="global-reset-source" hidden></span><span class="calendar-chevron" aria-hidden="true"></span></button><div class="global-reset-meta"><span id="global-reset">尚無資料</span><span id="global-countdown" hidden></span></div><div class="reset-calendar" id="reset-calendar" hidden><p class="global-source-line"><span>最近五週</span><button id="open-global-reset-source" type="button" title="查看公開社群紀錄（非 OpenAI 官方）">codex-reset.com</button></p><div id="calendar-grid" class="calendar-grid" aria-label="Global Reset 日曆"></div><div id="calendar-detail" class="calendar-detail" aria-live="polite"></div><div class="calendar-key"><span class="observed-key">● 已重置</span><span class="announced-key">○ 公告期限</span></div></div></section>',
'</main>',
'<main class="page" id="page-schedule">',
'<p class="note" id="sync-plan-note" role="status" hidden></p>',
'<h3>模式</h3><div class="button-row mode-row"><select id="mode"><option value="off">關閉</option><option value="auto">持續接續（全週不設錨點）</option><option value="custom">自訂：錨點／接續</option></select><button id="apply-mode">套用</button></div>',
'<section id="missed-policy-block" class="card compact"><div class="setting-row"><label for="missed-policy">錨點被占用</label><select id="missed-policy"><option value="at_reset">A．視窗結束立即接續</option><option value="next_slot">B．下一個預定時段接續</option><option value="skip_today">C．今日停止接續</option></select></div><p class="note" id="missed-policy-hint">06:00 若已有 5h 視窗，改在 11:00 補接續，後續依實際重置時間執行。</p></section>',
'<section class="card compact"><h2>下次執行</h2><p id="alarm">尚未排程</p></section>',
'<section class="card compact"><h2>預估</h2><p id="schedule-preview">排程已關閉</p></section>',

'<section class="card editor-card"><div class="card-title"><strong>每週預設</strong><button class="small" id="weekly-edit">編輯</button></div><p id="weekly-summary">—</p></section>',
'<section class="card editor-card"><div class="card-title"><strong>今天</strong><button class="small" id="today-edit">編輯</button></div><p id="today-summary">使用每週預設</p></section>',
'<section class="card editor-card"><div class="card-title"><strong>明天</strong><button class="small" id="tomorrow-edit">編輯</button></div><p id="tomorrow-summary">使用每週預設</p></section>',
'</main>',
'<main class="page history-page" id="page-history">',
'<div class="history-viewport"><div class="history-charts" id="history-scroll" role="region" tabindex="0" aria-label="每日用量歷程，可向上捲動"><div id="history-days"></div></div><div id="history-rail" aria-hidden="true" hidden><div id="history-thumb"></div></div></div>',

'<section class="card history-events"><h2>事件與採樣</h2><div id="event-list">尚無用量採樣</div></section>',
'</main>',
'<main class="page" id="page-settings">',
'<section class="card compact"><h2>ChatGPT</h2><p id="settings-account">尚未登入</p></section>',
'<div class="setting-row version-row"><label>版本</label><span id="app-version" role="status">讀取中…</span></div>',
'<div class="button-row"><button class="action" id="login">登入</button><button class="action" id="logout">登出</button></div>',
'<div class="setting-row"><label for="theme">主題</label><select id="theme"><option value="system">跟隨系統</option><option value="light">淺色</option><option value="dark">深色</option></select></div>',
'<div class="setting-row"><label for="language">語言</label><select id="language"><option value="system">跟隨系統</option><option value="zh-TW">繁體中文</option><option value="en">English</option></select></div>',
'<div class="setting-row"><label for="sample">採樣間隔</label><select id="sample"><option value="10">10 分鐘</option><option value="15">15 分鐘</option><option value="30">30 分鐘</option><option value="60">60 分鐘</option></select></div>',
 '<section class="card compact sync-card"><div class="card-title sync-title"><h2>跨裝置同步</h2><button id="sync-toggle" class="small" type="button" aria-expanded="false" aria-controls="sync-details">設定</button></div><p id="sync-status" role="status" aria-live="polite">確認中…</p>',
'<div id="sync-details" hidden><p class="note" id="sync-counts" hidden></p><p class="note" id="sync-hint">同帳號同步，不同帳號資料分開。先配對已有排程的裝置。</p>',
'<form id="sync-form" autocomplete="off"><label for="sync-endpoint">同步網址</label><input id="sync-endpoint" type="url" autocomplete="off" spellcheck="false" autocapitalize="none" maxlength="512" placeholder="https://…" required>',
'<label for="sync-code">配對碼</label><input id="sync-code" type="password" autocomplete="new-password" spellcheck="false" autocapitalize="none" maxlength="64" placeholder="64 位十六進位字元" required>',
'<label class="sync-history"><input type="checkbox" id="sync-history">同步此帳號的既有歷程</label>',
'<div class="button-row"><button class="primary" id="sync-pair" type="submit" disabled>配對</button><button id="sync-recheck" type="button">重新檢查</button><button id="sync-disable" type="button" disabled>停用同步</button></div></form>',
'<p class="note sync-feedback" id="sync-feedback" role="status" aria-live="polite" hidden></p></div></section>',
'<h3>通知</h3><div class="button-row"><label class="notification-switch"><input type="checkbox" id="native-toggle">啟用通知</label><button id="native-permission" class="small" hidden>允許權限</button></div>',
'<h3>ntfy（選用，預設關閉）</h3><input id="ntfy" type="url" spellcheck="false" placeholder="未設定，按「建立」產生隨機專屬網址">',
'<div class="button-row ntfy-actions"><button id="ntfy-new">建立</button><button id="ntfy-test">測試</button><button id="ntfy-copy">複製</button><button id="ntfy-save">儲存</button></div>',
'<p class="note">最近發送：<span id="ntfy-status">未設定</span></p>',


'</main></div>',
'<div role="status" aria-live="polite" id="toast" class="toast" hidden><span id="toast-message"></span><button type="button" id="toast-close" aria-label="關閉通知" title="關閉">×</button></div>',
'<dialog id="reset-dialog" class="modal"><h2 id="reset-dialog-title">Banked Reset</h2><p id="reset-dialog-desc"></p><div class="dialog-buttons">',
'<button id="reset-arm">用盡後自動使用一次</button><button id="reset-exhausted">已用盡，立即重置</button><button id="reset-now">立即使用（含部分用量）</button><button id="reset-cancel">取消</button></div></dialog>',
'<dialog id="rule-dialog" class="modal"><h2 id="rule-title">編輯排程</h2><p class="note">每個錨點可設定「後續自動」次數；每次依實際 5h reset 決定接續時間。</p><label class="override-row" id="override-wrap" hidden><input type="checkbox" id="override-checkbox">覆寫每週預設</label>',
'<p class="note" id="override-hint" hidden>關閉覆寫＝照每週預設；開啟後可選接續或自訂錨點。</p><div id="day-resume-row" class="day-resume-row" hidden><label><input type="checkbox" id="day-resume"> 首項依 5h 實際重置時間接續</label><label>後續自動 <select id="day-resume-count"></select></label><p id="day-resume-hint" class="note"></p></div><div id="rule-list"></div>',
'<button class="action" id="rule-add">＋ 新增起始規則</button><button class="action" id="rule-recommended">套用建議：06:00 ＋ 接續 3 次</button>',
'<div class="dialog-footer"><button id="rule-cancel">取消</button><button class="primary" id="rule-save">儲存</button></div></dialog>'
].join(""),localizeMarkup(app));
const androidRuntime=/Android/i.test(navigator.userAgent);
let checkAlarmPolicy:()=>Promise<void>=async()=>{};
if(androidRuntime){
  const policy=document.createElement("section");
  policy.className="card compact";
  (policy.innerHTML='<h2>Android 背景排程</h2><p id="android-policy-status" role="status">正在確認系統設定…</p>'+
   '<div class="button-row"><button id="android-exact" hidden>精準鬧鐘</button><button id="android-battery" hidden>電池最佳化</button></div>'+
   '<div class="button-row"><button id="android-app">應用程式設定</button><button id="android-recheck">重新檢查</button></div>'+
   '<p class="note">若需準時排程，請允許精準鬧鐘及背景執行。這裡使用 Android 標準系統 API 與設定頁。部分裝置另有背景限制或自動啟動設定，請依裝置提供的選項允許。強制停止後須重新開啟 App。設定不代表系統一定會準時喚醒。</p>',localizeMarkup(policy));
  document.querySelector("#page-settings")?.append(policy);
  checkAlarmPolicy=async()=>{
    try{
      const v=await invoke<{exact_alarm:boolean;exact_alarm_supported:boolean;battery_exempt:boolean;background_restricted:boolean|null;power_save:boolean;last_alarm_received:string;last_backup_received:string;last_sampling_ms:number;next_alarm_ms:number;sampling_job_pending:boolean;backup_job_pending:boolean}>("android_platform_status");
      const fmt=(ms:number)=>ms>0?fdate(new Date(ms).toISOString()):"尚無紀錄";
      const lines=[
       v.exact_alarm_supported?(v.exact_alarm?"精準鬧鐘：允許":"精準鬧鐘：未允許，可能延遲"):"精準鬧鐘：此 Android 版本無需額外權限",
       v.battery_exempt?"電池最佳化：不受限制":"電池最佳化：可能限制背景更新",
       v.background_restricted===null?"背景限制：此版本無法檢查":v.background_restricted?"背景限制：已限制，請設為不受限制":"背景限制：系統未標記限制（廠牌限制仍需確認）",
       v.power_save?"省電模式：開啟，可能延遲":"省電模式：關閉",
       "預定鬧鐘："+fmt(v.next_alarm_ms),
       "最後收到鬧鐘："+(v.last_alarm_received||"尚無紀錄"),
       "最後保底 Job："+(v.last_backup_received||"尚無紀錄"),
       "最近背景採樣嘗試："+fmt(v.last_sampling_ms),
       "採樣 Job："+(v.sampling_job_pending?"已排入":"未排入")+" · 保底 Job："+(v.backup_job_pending?"已排入":"未排入")
      ];
      setText($("android-policy-status"),lines.join("\n"));
      $("android-exact").hidden=!v.exact_alarm_supported||v.exact_alarm;
      $("android-battery").hidden=v.battery_exempt;
    }catch{
      setText($("android-policy-status"),"無法讀取 Android 系統狀態，請重新檢查或開啟應用程式設定。");
    }
  };
  for(const kind of ["exact","battery","app"]){
    document.getElementById("android-"+kind)?.addEventListener("click",async()=>{
      try{await invoke("android_open_system_settings",{kind});}
      catch(e){toast("無法開啟設定："+String(e));}
    });
  }
  $("android-recheck").onclick=()=>void checkAlarmPolicy();
  document.addEventListener("visibilitychange",()=>{if(!document.hidden)void checkAlarmPolicy();});

}

let snapshot:Snapshot|null=null;
let syncStatus:SyncStatus|null=null;
let syncStatusUnavailable=false,syncBusy=false,syncLoading=false,syncRevision=0;
let syncStatusTask:Promise<void>|null=null;
let lastCoordinationAttempt=0;
let runtimeVersion=false,syncMessage="";
let syncExpanded:boolean|null=null;
const syncEndpoint=$("sync-endpoint") as HTMLInputElement;
const syncCode=$("sync-code") as HTMLInputElement;
const syncHistory=$("sync-history") as HTMLInputElement;
function showVersion(version:unknown){
 if(typeof version==="string"&&/^\d+\.\d+\.\d+(?:[-+][A-Za-z0-9.-]+)?$/.test(version)){
  setText($("app-version"),"v"+version);return true;
 }
 return false;
}
async function loadVersion(){
 try{runtimeVersion=showVersion(await getVersion());}catch{/* fallback to native sync status version */}
 if(!runtimeVersion){
  if(!showVersion(syncStatus?.version))setText($("app-version"),"無法讀取");
 }
}
function syncLeaseCurrent(s:SyncStatus|null){
 return !!s?.leader&&!!s.leader_expires_at&&s.leader_expires_at*1000>Date.now()&&!s.error&&!syncStatusUnavailable&&(s.role==="leader"||s.role==="follower");
}
function syncPlanEditable(){
 return !(syncStatus?.enabled&&syncStatus.paired&&syncStatus.role==="follower"&&syncLeaseCurrent(syncStatus));
}
function renderSync(){
 const s=syncStatus;
 const available=!syncStatusUnavailable&&!!s;
 const signed=!!snapshot?.signed_in;
 const paired=!!s?.paired&&!!s?.enabled;
 if(!signed){syncCode.value="";syncHistory.checked=false;}
 const platform=(v:SyncStatus["leader"])=>v==="desktop"?"電腦":v==="android"?"手機":"尚未確認";
 const details:string[]=[];
 const current=syncLeaseCurrent(s);
 let quality="muted";
 if(syncStatusUnavailable){
  details.push("同步狀態無法確認");
  if(paired)details.push("保留本機排程");
  quality="warn";
 }else if(!s){details.push("同步狀態確認中…");}
 else if(!s.enabled){details.push("同步未啟用");}
 else if(!s.paired){details.push("未完成配對");quality="warn";}
 else if(s.role==="offline"||s.error){details.push("同步離線 · 本機排程仍有效");quality="warn";}
 else if(!current){
  details.push("主控待確認"+(s.leader?"（上次："+platform(s.leader)+"）":""));quality="warn";
 }else{
  details.push("主控："+platform(s.leader));
  quality="ok";
  if(s.history_complete===true){details.push("同步完成"+(s.updated_at?" "+fdate(new Date(s.updated_at*1000).toISOString()):""));}
  else if(s.has_more||((s.backlog??0)>0)){
   details.push("歷程同步中"+((s.backlog??0)>0?"（待傳 "+s.backlog+" 筆以上）":""));quality="warn";
  }else{details.push("歷程尚未確認");quality="warn";}
 }
 if(s?.enabled&&s.paired&&!(current&&s.history_complete===true))details.push("同步 "+(s.updated_at?fdate(new Date(s.updated_at*1000).toISOString()):"尚無紀錄"));
 if(!signed)details.push("請先登入 ChatGPT");
 const summary=details.join(" · ");
 setText($("sync-status"),summary);
 const updating=refreshing||!!snapshot?.refresh_in_progress;
 setText($("home-sync-status"),updating?
  (current?"主控："+platform(s?.leader??null)+" · ":"")+"更新中…":summary);
 $("home-sync-status").dataset.quality=quality;
 $("sync-status").dataset.quality=quality;
 // Keep the two main screens compact; transfer counts are in expanded details.
 const count=$("sync-counts");
 setText(count,s?.enabled&&s.paired&&(s.uploaded!=null||s.downloaded!=null)?
  "本次傳送 "+(s.uploaded??0)+" 筆 · 接收 "+(s.downloaded??0)+" 筆":"");
 count.hidden=!count.textContent;
 const expanded=syncExpanded??(!!s&&!paired&&signed);
 $("sync-details").hidden=!expanded;
 $("sync-toggle").setAttribute("aria-expanded",String(expanded));
 setText($("sync-toggle"),expanded?"收合":"設定");
 $("sync-hint").hidden=paired;
 $("sync-code").hidden=paired;
 document.querySelector<HTMLElement>('label[for="sync-code"]')!.hidden=paired;
 syncHistory.closest("label")!.hidden=paired;
 $("sync-pair").hidden=paired;
 $("sync-disable").hidden=!s?.enabled;
 const planEditable=syncPlanEditable();
 $("sync-plan-note").hidden=planEditable;
 setText($("sync-plan-note"),planEditable?"":"本機目前為備援，排程設定請在主要裝置（"+platform(s?.leader??null)+"）調整。");
 for(const id of ["mode","apply-mode","missed-policy","weekly-edit","today-edit","tomorrow-edit","rule-save"]){
  ($(id) as HTMLButtonElement|HTMLSelectElement).disabled=!planEditable;
 }
 // Never display raw IPC errors; a transport error could include a private credential.
 $("sync-feedback").hidden=!syncMessage;
 setText($("sync-feedback"),syncMessage);
 syncEndpoint.disabled=syncBusy||!signed||paired||!available;
 syncCode.disabled=syncEndpoint.disabled;
 syncHistory.disabled=syncEndpoint.disabled;
 ($("sync-pair") as HTMLButtonElement).disabled=syncEndpoint.disabled;
 ($("sync-disable") as HTMLButtonElement).disabled=syncBusy||!s?.enabled;
 ($("sync-recheck") as HTMLButtonElement).disabled=syncBusy||syncLoading;
 setText($("sync-pair"),syncBusy?"處理中…":"配對");
 if(s&&!runtimeVersion)showVersion(s.version);
 if(s?.endpoint&&document.activeElement!==syncEndpoint&&(!syncEndpoint.value||paired))syncEndpoint.value=s.endpoint;
}
async function refreshSyncStatus(active=false,force=false){
 if(syncBusy)return;
 if(active)lastCoordinationAttempt=Date.now();
 if(syncStatusTask){
  await syncStatusTask;
  if(!active&&!force)return;
  if(syncBusy)return;
 }
 syncLoading=true;renderSync();
 const revision=syncRevision;
 const task=(async()=>{
  try{
   const s=await invoke<SyncStatus>(active?"sync_now":"sync_status");
   if(revision===syncRevision){
    if(!s||typeof s.enabled!=="boolean")throw new Error("invalid status");
    syncStatus=s;syncStatusUnavailable=false;
   }
  }catch{
   if(revision===syncRevision)syncStatusUnavailable=true;
  }
 })();
 syncStatusTask=task;
 try{await task;}finally{
  if(syncStatusTask===task){syncStatusTask=null;syncLoading=false;renderSync();}
 }
}
// A live desktop can preempt a phone's still-valid lease. Refresh cached
// coordination on entering settings/foreground when older than 90 seconds,
// without adding network calls on every tab click or render.
async function refreshCoordinationIfStale(){
 if(document.hidden||refreshing||snapshot?.refresh_in_progress||!snapshot?.signed_in)return;
 await refreshSyncStatus();
 if(!syncStatus?.paired||!syncStatus.enabled||syncBusy||refreshing)return;
 const now=Date.now(),updated=(syncStatus.updated_at??0)*1000;
 if(now-lastCoordinationAttempt<90_000||updated>0&&now-updated<90_000)return;
 await refreshSyncStatus(true);
 await loadLocalState().catch(()=>{});
}
$("sync-toggle").onclick=()=>{
 const wasExpanded=$("sync-toggle").getAttribute("aria-expanded")==="true";
 syncExpanded=!wasExpanded;
 if(wasExpanded){syncCode.value="";syncHistory.checked=false;syncMessage="";}
 renderSync();
};
$("sync-recheck").onclick=()=>{syncMessage="";void refreshSyncStatus(true).finally(()=>loadLocalState().catch(()=>{}));};
($("sync-form") as HTMLFormElement).onsubmit=async e=>{
 e.preventDefault();
 if(syncBusy||syncStatusUnavailable||!snapshot?.signed_in||syncStatus?.paired)return;
 syncMessage="";
 let endpoint:URL;
 try{
  endpoint=new URL(syncEndpoint.value.trim());
  if(endpoint.protocol!=="https:"||endpoint.username||endpoint.password||endpoint.search||endpoint.hash)throw Error();
 }catch{syncMessage="請輸入無帳密、查詢參數或片段的 HTTPS 網址。";renderSync();return;}
 if(!/^[0-9a-fA-F]{64}$/.test(syncCode.value)){
  syncMessage="配對碼須為 64 位十六進位字元。";renderSync();return;
 }
 const code=syncCode.value.toLowerCase(),includeHistory=syncHistory.checked;
 syncCode.value="";syncHistory.checked=false;
 syncBusy=true;syncRevision++;renderSync();
 try{
  syncStatus=await invoke<SyncStatus>("sync_configure",{endpoint:endpoint.toString(),code,includeHistory});
  syncStatusUnavailable=false;
  if(syncStatus.paired&&!syncStatus.error&&syncStatus.role!=="offline"){
   syncExpanded=false;syncMessage="";
  }else{syncMessage="配對未完成，請檢查網路與配對碼。";}
 }catch{syncMessage="配對失敗，請檢查網路、登入帳號、同步服務與配對碼後重試。";}
 finally{syncBusy=false;renderSync();void refreshSyncStatus();}
};
$("sync-disable").onclick=async()=>{
 if(syncBusy||!syncStatus?.enabled)return;
 if(!confirm(t("停用本機跨裝置同步？不會刪除本機歷程或變更既有排程設定。")))return;
 syncMessage="";syncBusy=true;syncRevision++;renderSync();
 try{
  syncStatus=await invoke<SyncStatus>("sync_disable");
  syncStatusUnavailable=false;
  syncExpanded=true;syncMessage="已停用。";
 }catch{syncMessage="停用失敗，請重新確認同步狀態後再試。";}
 finally{syncCode.value="";syncHistory.checked=false;syncBusy=false;renderSync();void refreshSyncStatus();}
};

let samples:Sample[]=[];
const chronological=(rows:Sample[]):Sample[]=>rows.filter(s=>Number.isFinite(Date.parse(s.at)))
 .sort((a,b)=>Date.parse(a.at)-Date.parse(b.at));
let events:Event[]=[];
let expandedHistory=false;
let expandedSamples=false;
let page="status";
const wideLayout=matchMedia("(min-width: 940px)");
let theme="system";
let notificationPermission:boolean|null=null;
let notificationPermissionError="";
let toastTimer:ReturnType<typeof setTimeout>|undefined;
let lastDisplayedError="";
let loginInProgress=false;
let loginFailure="";
const firstLoginKey="codexcredits-login-intro-v1";
function markLoginIntroduced(){try{localStorage.setItem(firstLoginKey,"1");}catch{/* storage unavailable */}}
function loginIntroduced(){try{return localStorage.getItem(firstLoginKey)==="1";}catch{return false;}}
let lastForegroundRefresh=0;
let refreshing=false;
let editing:"weekly"|"today"|"tomorrow"="weekly";
let draft:Rule[]=[];
let overrideOn=false;
let resumeAutoCount:number|null=null;
const charts:Record<string,echarts.ECharts>={};
const getChart=(id:string)=>charts[id]??(charts[id]=echarts.init(document.getElementById(id+"-plot")??$(id),undefined,{renderer:"canvas"}));
// History uses lightweight day placeholders; only the viewport and its two
// neighbouring days own charts/canvases. Retain the scroll anchor across refreshes.
let historyDays:string[]=[],historyRowHeight=160,historyInitialized=false,historyFrame=0;
let historyAnalysis:{windows:ReturnType<typeof interruptAtNextReset>;weekly:ReturnType<typeof observedQuotaWindows>}|null=null;
const historyScroll=$("history-scroll");
const historyKey=(id:string)=>id.startsWith("history-day-");
function disposeHistory(id:string){const chart=charts[id];if(chart)chartTouchListeners.get(chart)?.abort();chart?.dispose();delete charts[id];delete chartReadoutData[id];delete chartSelection[id];}
// Android WebViews use an overlay scrollbar that disappears when idle.
// Mirror scroll position in a thin permanent rail when older days exist.
function updateHistoryRail(){
 const rail=$("history-rail"),thumb=$("history-thumb");
 const viewport=historyScroll.clientHeight,total=historyScroll.scrollHeight;
 const scrollable=viewport>0&&total-viewport>2;
 rail.hidden=!scrollable;
 if(!scrollable)return;
 const height=Math.max(18,viewport*viewport/total);
 const top=(viewport-height)*historyScroll.scrollTop/(total-viewport);
 thumb.style.height=height+"px";
 thumb.style.transform="translateY("+Math.round(top)+"px)";
}
function historyAtEnd(){return historyScroll.scrollHeight-historyScroll.clientHeight-historyScroll.scrollTop<6;}
function historyDayKeys():string[]{
 const current=today(),d=new Date();d.setHours(0,0,0,0);d.setDate(d.getDate()-1);
 for(const row of [...samples,...resetHistoryEvents(events,snapshot?.global?.last_reset_at,Date.now())]){
  const t=new Date(row.at);if(!Number.isFinite(t.getTime()))continue;t.setHours(0,0,0,0);
  if(t<d)d.setTime(t.getTime());
 }
 const keys:string[]=[];
 for(;d.getTime()<=new Date(current+"T23:59:59").getTime();d.setDate(d.getDate()+1)){
  const k=[d.getFullYear(),String(d.getMonth()+1).padStart(2,"0"),String(d.getDate()).padStart(2,"0")].join("-");
  keys.push(k);
 }
 return keys;
}
function syncHistoryDays(reloadDays=false){
 if(!historyScroll.clientHeight)return;
 const days=reloadDays||!historyDays.length?historyDayKeys():historyDays,height=Math.max(112,Math.floor(historyScroll.clientHeight/2));
 const changed=days.join("|")!==historyDays.join("|"),resized=height!==historyRowHeight;
 if(!changed&&!resized&&historyInitialized){updateHistoryRail();return;}
 const follow=!historyInitialized||historyAtEnd();
 const priorIndex=Math.min(historyDays.length-1,Math.max(0,Math.floor(historyScroll.scrollTop/historyRowHeight)));
 const priorDay=historyDays[priorIndex],fraction=(historyScroll.scrollTop-priorIndex*historyRowHeight)/historyRowHeight;
 if(changed){
  for(const id of Object.keys(charts))if(historyKey(id))disposeHistory(id);
  historyDays=days;
  $("history-days").replaceChildren(...days.map(day=>{
   const el=document.createElement("div");el.id="history-day-"+day;el.className="history-chart";
   el.dataset.day=day;setAttribute(el,"aria-label",day+" 用量圖表");
   const plot=document.createElement("div");plot.id=el.id+"-plot";plot.className="history-plot";
   const readout=document.createElement("div");readout.id=el.id+"-readout";readout.className="chart-readout";
   el.append(plot,readout);return el;
  }));
 }
 historyRowHeight=height;historyScroll.style.setProperty("--history-day-height",height+"px");
 const index=historyDays.indexOf(priorDay);
 historyScroll.scrollTop=follow?historyScroll.scrollHeight-historyScroll.clientHeight:Math.max(0,(Math.max(0,index)+fraction)*height);
 historyInitialized=true;updateHistoryRail();
}
function refreshHistoryAnalysis(){
 const u=snapshot?.usage,now=Date.now();
 const observed=actualFiveHourWindows(samples,u?.five_reset,!!u?.primary_confirmed,now);
 historyAnalysis={windows:interruptAtNextReset([...observed,...eventConfirmedFiveHourWindows(events,observed,now)]),
  weekly:observedQuotaWindows(samples,"weekly",u?.weekly_reset,false,now)};
}
function renderVisibleHistory(force=false){
 if(!historyScroll.clientHeight||!snapshot)return;
 syncHistoryDays(force);if(!historyAnalysis||force)refreshHistoryAnalysis();
 const first=Math.max(0,Math.floor(historyScroll.scrollTop/historyRowHeight)-1),
  last=Math.min(historyDays.length-1,Math.ceil((historyScroll.scrollTop+historyScroll.clientHeight)/historyRowHeight));
 const needed=new Set(historyDays.slice(first,last+1).map(d=>"history-day-"+d));
 for(const id of Object.keys(charts))if(historyKey(id)&&!needed.has(id))disposeHistory(id);
 for(const day of historyDays.slice(first,last+1)){
  const id="history-day-"+day;
  if(!charts[id]||force)paintHistory(id,day);
 }
}
historyScroll.addEventListener("scroll",()=>{
 if(historyFrame)return;
 historyFrame=requestAnimationFrame(()=>{
  historyFrame=0;
  updateHistoryRail();
  for(const id of Object.keys(charts))if(historyKey(id)){charts[id].dispatchAction({type:"hideTip"});clearChartReadout(id);}
  renderVisibleHistory();
 });
},{passive:true});
// Vertical touch is a scroll gesture; suppress ECharts' move handlers while
// keeping the browser's native pan-y action. A deliberate tap still shows a tip.
let historyTouch:{x:number;y:number;vertical:boolean}|null=null;
historyScroll.addEventListener("touchstart",e=>{const p=e.touches[0];if(p)historyTouch={x:p.clientX,y:p.clientY,vertical:false};},{capture:true,passive:true});
historyScroll.addEventListener("touchmove",e=>{const p=e.touches[0],g=historyTouch;if(!p||!g)return;
 if(Math.abs(p.clientY-g.y)>6&&Math.abs(p.clientY-g.y)>Math.abs(p.clientX-g.x))g.vertical=true;
 if(g.vertical)e.stopPropagation();
},{capture:true,passive:true});
historyScroll.addEventListener("touchend",e=>{if(historyTouch?.vertical)e.stopPropagation();historyTouch=null;},{capture:true,passive:true});
historyScroll.addEventListener("touchcancel",()=>{historyTouch=null;},{passive:true});
// Hidden pages have no layout box; resize only the small set of live canvases.
const resizeVisibleCharts=()=>{
 if(historyScroll.clientHeight&&snapshot){syncHistoryDays();renderVisibleHistory();updateHistoryRail();}
 for(const [id,chart] of Object.entries(charts))if(document.getElementById(id)?.getClientRects().length)chart.resize();
};
const safeRemaining=(used:number|null|undefined)=>used==null?null:Math.max(0,Math.min(100,100-used));
const percent=(used:number|null|undefined)=>{const n=safeRemaining(used);return n==null?"—":Math.round(n)+"% 剩餘"};
const fdate=compactLocalDateTime;
const localizedWeekday=(time:number,edge=false)=>locale()==="en"?weekday(new Date(time).getDay())+(edge?weekdayTick(time,true).slice(1):""):weekdayTick(time,edge);
const ftime=(s:string|null|undefined)=>s?new Date(s).toLocaleTimeString("zh-TW",{hour:"2-digit",minute:"2-digit",hour12:false}):"—";
const today=(offset=0)=>{const d=new Date();d.setDate(d.getDate()+offset);return [d.getFullYear(),String(d.getMonth()+1).padStart(2,"0"),String(d.getDate()).padStart(2,"0")].join("-")};
const hhmm=(r:Rule)=>String(r.hour).padStart(2,"0")+":"+String(r.minute).padStart(2,"0");
const ruleLabel=(r:Rule,weekly:boolean)=>{
 const days=Array.from({length:7},(_,i)=>weekday((i+1)%7)).filter((_,i)=>r.days[i]).join(" ");
 if(r.start_kind==="resume")return (weekly?(days||"未選")+"\n":"")+"持續接續（依實際 5h 重置）";
 const base=hhmm(r);
 let continuation="";
 for(let i=1;i<=r.auto_count;i++){
  const t=(r.hour*60+r.minute+i*300)%1440;
  continuation+=" → "+String(Math.floor(t/60)).padStart(2,"0")+":"+String(t%60).padStart(2,"0");
 }
 return (weekly?(days||"未選")+"\n":"")+base+continuation;
};
const allRules=(date:string)=>{
 if(!snapshot)return [];
 const ov=snapshot.settings.overrides[date];
 if(ov?.enabled)return ov.rules.filter(r=>r.enabled);
 const day=(new Date(date+"T12:00:00").getDay()+6)%7;
 return snapshot.settings.rules.filter(r=>r.enabled&&r.days[day]);
};
const closeToast=()=>{
 if(toastTimer!==undefined)clearTimeout(toastTimer);
 toastTimer=undefined;
 $("toast").hidden=true;
};
const toast=(message:string)=>{
 closeToast();
 setText($("toast-message"),message);
 $("toast").hidden=false;
 // Keep warnings a little longer but never cover the page indefinitely.
 const duration=/失敗|錯誤|401|無法|權限|逾期|不允許|failed|error|denied/i.test(message)?8000:4000;
 toastTimer=setTimeout(closeToast,duration);
};
$("toast-close").onclick=closeToast;
const call=async<T>(name:string,args?:Record<string,unknown>):Promise<T>=>invoke<T>(name,args);

function showPage(name:string){
 resetPager();
 if(name!==page)closeToast();
 page=name;
 const group=name==="status"||name==="history"?"usage":"planning";
 const pages=wideLayout.matches?(group==="usage"?["status","history"]:["schedule","settings"]):[name];
 if(pages.includes("settings")){void refreshNotificationPermission();void checkAlarmPolicy();}
 else{syncCode.value="";syncHistory.checked=false;syncExpanded=null;syncMessage="";}
 if(pages.includes("settings")||pages.includes("schedule"))void refreshCoordinationIfStale();
 else void refreshSyncStatus();
 for(const btn of Array.from(document.querySelectorAll<HTMLButtonElement>(".tab"))){
  const selected=btn.dataset.group?btn.dataset.group===group:btn.dataset.tab===name;
  btn.classList.toggle("active",selected);btn.setAttribute("aria-selected",String(selected));
 }
 for(const item of Array.from(document.querySelectorAll<HTMLElement>(".page"))){
  const visible=pages.includes(item.id.slice("page-".length));
  item.classList.toggle("visible",visible);item.inert=!visible;
 }
 window.requestAnimationFrame(()=>{resizeVisibleCharts();draw();});
}
for(const btn of Array.from(document.querySelectorAll<HTMLButtonElement>(".tab"))){
 btn.onclick=()=>showPage(btn.dataset.tab??(btn.dataset.group==="planning"?"schedule":"status"));
}
// On narrow screens, move the real neighbouring page with the finger.
// A chart owns its own gesture; form fields, buttons and vertical scrolling
// retain their native behaviour. No cloning of charts, dialogs or inputs.
const swipeTabs=["status","history","schedule","settings"];
const swipeSurface=document.querySelector<HTMLElement>(".content")!;
const reduceMotion=matchMedia("(prefers-reduced-motion: reduce)");
const gestureExcluded=".quota-chart,.history-chart,.chart-readout,button,input,select,textarea,label,a,[contenteditable],dialog";
type PagerGesture={x:number;y:number;axis:"x"|"y"|null;from:HTMLElement;next:HTMLElement|null;dx:number;lastX:number;lastTime:number;velocity:number};
let swipe:PagerGesture|null=null,settleTimer:ReturnType<typeof setTimeout>|undefined;
function resetPager(){
 if(settleTimer!==undefined)clearTimeout(settleTimer);
 settleTimer=undefined;swipe=null;
 swipeSurface.classList.remove("pager-dragging","pager-settling");
 for(const item of Array.from(swipeSurface.querySelectorAll<HTMLElement>(".page"))){
  item.classList.remove("swipe-preview");item.style.removeProperty("transform");
 }
}
function pagerTransform(g:PagerGesture,dx:number){
 g.from.style.transform=`translate3d(${dx}px,0,0)`;
 if(g.next){
  const side=swipeTabs.indexOf(g.next.id.slice(5))>swipeTabs.indexOf(page)?1:-1;
  g.next.style.transform=`translate3d(${dx+side*swipeSurface.clientWidth}px,0,0)`;
 }
}
function previewNeighbour(g:PagerGesture,dx:number){
 const name=swipeTabs[swipeTabs.indexOf(page)+(dx<0?1:-1)];
 const next=name?$("page-"+name):null;
 if(next===g.next)return;
 if(g.next){g.next.classList.remove("swipe-preview");g.next.style.removeProperty("transform");}
 g.next=next;
 if(next){
  next.classList.add("swipe-preview");next.inert=true;
  pagerTransform(g,dx);
  // Size and paint only the single neighbour, not the entire retained history.
  for(const [id,chart] of Object.entries(charts))if(next.contains(document.getElementById(id)))chart.resize();
  drawPage(name);
 }
}
function settlePager(commit:boolean){
 const g=swipe;if(!g)return;
 swipe=null;
 const name=commit&&g.next?g.next.id.slice(5):null;
 const end=name?Math.sign(g.dx)*swipeSurface.clientWidth:0;
 swipeSurface.classList.remove("pager-dragging");
 swipeSurface.classList.add("pager-settling");
 pagerTransform(g,end);
 // Use a bounded completion even if the WebView suppresses transitionend.
 const finish=()=>{if(name)showPage(name);else resetPager();};
 if(reduceMotion.matches)finish();else settleTimer=setTimeout(finish,230);
}
app.addEventListener("touchstart",e=>{
 const target=e.target as Element;
 if(e.touches.length!==1){if(swipe?.axis==="x")settlePager(false);else swipe=null;return;}
 if(wideLayout.matches||settleTimer!==undefined||target.closest(gestureExcluded)||document.querySelector("dialog[open]"))return;
 const t=e.touches[0];swipe={x:t.clientX,y:t.clientY,axis:null,from:$("page-"+page),next:null,dx:0,lastX:t.clientX,lastTime:performance.now(),velocity:0};
},{capture:true,passive:true});
app.addEventListener("touchmove",e=>{
 const g=swipe,t=e.touches[0];if(!g||!t)return;
 if(e.touches.length!==1){if(g.axis==="x")settlePager(false);else swipe=null;return;}
 const dx=t.clientX-g.x,dy=t.clientY-g.y;
 if(!g.axis&&(Math.abs(dx)>9||Math.abs(dy)>9)){
  g.axis=Math.abs(dx)>Math.abs(dy)*1.3?"x":"y";
  if(g.axis==="x")swipeSurface.classList.add("pager-dragging");
 }
 if(g.axis!=="x")return;
 if(e.cancelable)e.preventDefault();e.stopPropagation();
 const now=performance.now();
 g.velocity=(t.clientX-g.lastX)/Math.max(1,now-g.lastTime);g.lastX=t.clientX;g.lastTime=now;
 const limited=Math.max(-swipeSurface.clientWidth,Math.min(swipeSurface.clientWidth,dx));
 previewNeighbour(g,limited);
 g.dx=g.next?limited:limited*.22;
 pagerTransform(g,g.dx);
},{capture:true,passive:false});
app.addEventListener("touchend",e=>{
 const g=swipe;if(!g)return;
 if(g.axis!=="x"){swipe=null;return;}
 if(e.cancelable)e.preventDefault();e.stopPropagation();
 const distance=Math.abs(g.dx),flick=performance.now()-g.lastTime<100&&Math.abs(g.velocity)>.55&&Math.sign(g.velocity)===Math.sign(g.dx);
 settlePager(!!g.next&&(distance>=swipeSurface.clientWidth*.26||(distance>=34&&flick)));
},{capture:true,passive:false});
app.addEventListener("touchcancel",()=>{if(swipe?.axis==="x")settlePager(false);else swipe=null;},{capture:true,passive:true});
// Android native Back delegates to this handler before any activity navigation.
Object.assign(window,{codexCreditsBack:():boolean=>{
 const dialogs=Array.from(document.querySelectorAll<HTMLDialogElement>("dialog[open]"));
 const current=dialogs.at(-1);
 if(current){current.close();return true;}
 const home=snapshot?.signed_in?"status":"settings";
 if(page!==home){showPage(home);return true;}
 return false;
}});
wideLayout.addEventListener("change",()=>showPage(page));
showPage(page);
function applyTheme(value:string){
 theme=value;
 const dark=value==="dark"||(value==="system"&&matchMedia("(prefers-color-scheme: dark)").matches);
 document.documentElement.dataset.theme=dark?"dark":"light";
 draw();
}
matchMedia("(prefers-color-scheme: dark)").addEventListener("change",()=>{if(theme==="system")applyTheme(theme)});
// Apply the OS palette before settings load. The default setting is already
// "system", so a change-only check in render() cannot perform this first step.
applyTheme("system");
function renderNotificationStatus(){
 if(!snapshot)return;
 // The checkbox already conveys opt-in state. Show only actionable denial.
 ($("native-permission") as HTMLButtonElement).hidden=
   !(snapshot.settings.native_notify_enabled && notificationPermission===false);
}
async function refreshNotificationPermission(){
 try{notificationPermission=await isPermissionGranted();notificationPermissionError="";}
 catch(e){notificationPermission=null;notificationPermissionError=String(e);}
 renderNotificationStatus();
}
function chartPalette(){return theme==="dark"||(theme==="system"&&matchMedia("(prefers-color-scheme: dark)").matches)
 ?{text:"#a6acb7",grid:"#3d424b",bg:"#1f2227"}:{text:"#737983",grid:"#e2e5ea",bg:"#ffffff"};}
// Draw precise beginning/end markers instead of rounded fixed-hour ticks.
type ReadoutPoint=readonly [number,number|null];
type ReadoutSeries={label:string;points:readonly ReadoutPoint[];ideals?:readonly number[][][]};
type ReadoutData={series:readonly ReadoutSeries[];start:number;end:number;ideal?:readonly number[][]};
const chartReadoutData:Record<string,ReadoutData>={};
const chartSelection:Record<string,number>={};
// Keep the pointer line in the plot and the values entirely outside the plot.
// Use actual observations with their real timestamps rather than interpolated
// values across missing telemetry. A selected gap remains a gap.
function updateChartReadout(id:string,target:number){
 const el=document.getElementById(id+"-readout"),data=chartReadoutData[id],chart=charts[id];
 if(!el||!data||!chart||!Number.isFinite(target))return;
 chartSelection[id]=target;
 const tolerance=Math.max((snapshot?.settings.sampling_minutes??10)*90_000,(data.end-data.start)/Math.max(1,chart.getWidth())*8);
 let nearest=Infinity;
 for(const series of data.series)for(const [time,value] of series.points){
  if(value!==null&&Math.abs(time-target)<Math.abs(nearest-target))nearest=time;
 }
 const chosen=Number.isFinite(nearest)&&Math.abs(nearest-target)<=tolerance?nearest:target;
 const parts=[fdate(new Date(chosen).toISOString())];
 if(chosen===nearest){
  for(const series of data.series){
   const value=series.points.find(row=>row[0]===nearest&&row[1]!==null)?.[1];
   if(value!=null){
    const endpoints=series.ideals?.find(seg=>seg.length===2&&chosen>=seg[0][0]&&chosen<=seg[1][0]);
    const remaining=endpoints&&endpoints[1][0]>endpoints[0][0]?endpoints[0][1]+(endpoints[1][1]-endpoints[0][1])*(chosen-endpoints[0][0])/(endpoints[1][0]-endpoints[0][0]):null;
    const delta=remaining===null?null:Number((value-remaining).toFixed(1));
    parts.push(series.label+" "+Math.round(value)+"%"+(delta===null?"":" ("+(delta>0?"+":"")+delta+"pp)"));
   }
  }
 }else parts.push("無採樣");
 const ideal=data.ideal?.slice(0,-1).map((p,i)=>[p,data.ideal![i+1]]).find(seg=>chosen>=seg[0][0]&&chosen<=seg[1][0]);
 if(ideal&&ideal.length===2&&chosen>=ideal[0][0]&&chosen<=ideal[1][0]&&ideal[1][0]>ideal[0][0]){
  const [a,b]=ideal,remaining=a[1]+(b[1]-a[1])*(chosen-a[0])/(b[0]-a[0]);
  parts.push("理想 "+Math.round(remaining)+"%");
 }
 const markers=resetMarkers(events,snapshot?.credits?.available??[],snapshot?.global?.last_reset_at,data.start,data.end,Date.now());
 const deadline=announcedDeadline(snapshot?.global);
 if(deadline!==null&&deadline>=data.start&&deadline<=data.end)markers.push({at:deadline,label:"Global 公告期限",kind:"global"});
 const near=markers.filter(m=>Math.abs(m.at-target)<=(data.end-data.start)*8/Math.max(1,chart.getWidth()));
 for(const m of near)parts.push(m.label+" "+compactLocalDateTime(new Date(m.at).toISOString()));
 setText(el,parts.join(" · "));setAttribute(el,"title",parts.join(" · "));
}
function clearChartReadout(id:string){
 delete chartSelection[id];
 const el=document.getElementById(id+"-readout");if(el){setText(el,el.dataset.defaultReadout??"");setAttribute(el,"title",el.dataset.defaultReadout??"");}
}
const coarsePointer=matchMedia("(pointer: coarse)");
const readoutBound=new WeakSet<echarts.ECharts>();
const chartTouchListeners=new WeakMap<echarts.ECharts,AbortController>();
function bindChartReadout(id:string,chart:echarts.ECharts,data:ReadoutData){
 chartReadoutData[id]=data;
 if(!readoutBound.has(chart)){
  readoutBound.add(chart);
  const pick=(e:{offsetX:number;offsetY:number})=>{
   if(!chart.containPixel({gridIndex:0},[e.offsetX,e.offsetY]))return;
   const t=chart.convertFromPixel({xAxisIndex:0},e.offsetX);
   if(typeof t==="number")updateChartReadout(id,t);
  };
  chart.getZr().on("mousemove",e=>{if(!coarsePointer.matches)pick(e);});
  chart.getZr().on("click",pick);
  const plot=chart.getDom(),controller=new AbortController();
  chartTouchListeners.set(chart,controller);
  const signal=controller.signal;
  let gesture:{x:number;y:number;axis:"x"|"y"|null}|null=null;
  plot.addEventListener("touchstart",e=>{
   const t=e.touches[0];gesture=t&&e.touches.length===1?{x:t.clientX,y:t.clientY,axis:null}:null;
  },{passive:true,signal});
  plot.addEventListener("touchmove",e=>{
   const g=gesture,t=e.touches[0];if(!g||!t||e.touches.length!==1)return;
   const dx=Math.abs(t.clientX-g.x),dy=Math.abs(t.clientY-g.y);
   if(!g.axis&&(dx>6||dy>6))g.axis=dx>dy*1.2?"x":"y";
   if(g.axis!=="x")return;
   if(e.cancelable)e.preventDefault();
   const box=plot.getBoundingClientRect(),x=Math.max(5,Math.min(box.width-5,t.clientX-box.left)),y=Math.max(7,Math.min(box.height-30,t.clientY-box.top));
   const time=chart.convertFromPixel({xAxisIndex:0},x);
   if(typeof time==="number"){chart.dispatchAction({type:"updateAxisPointer",x,y});updateChartReadout(id,time);}
  },{passive:false,signal});
  plot.addEventListener("touchend",()=>{gesture=null;},{passive:true,signal});
  plot.addEventListener("touchcancel",()=>{gesture=null;},{passive:true,signal});

  chart.getZr().on("globalout",()=>{if(!coarsePointer.matches)clearChartReadout(id);});
 }
 if(chartSelection[id]!=null){if(chartSelection[id]>=data.start&&chartSelection[id]<=data.end)updateChartReadout(id,chartSelection[id]);else clearChartReadout(id);}
}
function timelineMarks(start:number,end:number,now:number,width:number){
 const markers=resetMarkers(events,snapshot?.credits?.available??[],snapshot?.global?.last_reset_at,start,end,now);
 const deadline=announcedDeadline(snapshot?.global,now);
 const all=[...markers,...(deadline!==null&&deadline>=start&&deadline<=end?[{at:deadline,label:"Global 公告期限",kind:"announced" as const}]:[])].sort((a,b)=>a.at-b.at);
 const short=(kind:typeof all[number]["kind"])=>kind==="announced"?"G 公告":kind==="global"?"G 重置":kind==="used"?"券已用":kind==="possible"?"疑似用券":"券到期";
 // In a week's view, even two resets many hours apart may be less than 12px
 // apart. Keep both lines, but put only one combined short label on the cluster.
 const minSpacing=(end-start)*13/Math.max(1,width-10);
 const clusters:(typeof all)[]=[];
 for(const marker of all){
  const group=clusters.at(-1);
  if(group&&marker.at-group[0].at<minSpacing)group.push(marker);else clusters.push([marker]);
 }
 return clusters.flatMap(group=>group.map((m,index)=>{
  const color=m.kind==="announced"?"#8068ce":m.kind==="global"?"#9c77c9":m.kind==="used"?"#2d9e83":m.kind==="possible"?"#aa8b58":"#e05252";
  const labels=[...new Set(group.map(x=>short(x.kind)))];
  return {xAxis:m.at,lineStyle:{color,width:1.5,type:"dashed" as const},
   label:{show:index===0,formatter:labels.join("/"),position:((m.at-start)/(end-start)<.08?"insideEndBottom":"insideEndTop") as "insideEndTop"|"insideEndBottom",rotate:90,color,fontSize:9}};
 }));
}
function budgetMarks(color="#2f80ed"){
 return weeklyBudgetGuides().map(yAxis=>({yAxis,lineStyle:{color,width:1,opacity:.22,type:"solid" as const},label:{show:false}}));
}
function paintQuota(id:string,used:number|null|undefined,reset:string|null|undefined,weekly:boolean,confirmed:boolean){
 const chart=getChart(id),p=chartPalette();
 const until=reset?Date.parse(reset):NaN,span=weekly?7*24*3600000:FIVE_HOUR_MS;
 const resetKnown=Number.isFinite(until)&&until>0;
 const now=Date.now();
 const plan=weekly?globalQuotaPlan(snapshot?.global,reset,used,now,snapshot?.usage?{used:snapshot.usage.five_hour,reset:snapshot.usage.five_reset,confirmed:snapshot.usage.primary_confirmed}:undefined):null;
 const valid=resetKnown&&(weekly||confirmed);
 const idleTimeline=!valid&&!weekly&&!!snapshot?.signed_in&&!!resetKnown;
 const start=valid?until-span:idleTimeline?now-FIVE_HOUR_MS:0;
 const end=valid?(plan?.end??until):idleTimeline?now+FIVE_HOUR_MS:0;
 const hasTimeline=valid||idleTimeline;
 const source=resetKnown?samples.filter(x=>{
  const t=Date.parse(x.at),r=weekly?x.weekly_reset:x.five_reset;
  return t>=start-60000&&t<=until+60000&&r&&Math.abs(Date.parse(r)-until)<=120000;
 }):[];
 // Unconfirmed reset_at can be a sliding placeholder. A sample alone
 // must not create 04:47–09:47 boundaries on the status card.
 const color=plan?"#9c77c9":weekly?"#e89134":"#2f80ed";
 const observed=historyObservationLines(source,valid&&!weekly?[{start,end:until,estimated:false}]:[],start,until+60001,snapshot?.settings.sampling_minutes??10);
 const actual=weekly?observed.weekly:observed.active;
 // Unconfirmed historical samples never justify an invented ideal 5h slope.
 const ideal=plan?plan.ideal:valid&&(weekly||confirmed)?[[start,100],[until,0]]:[];
 const inWindow=hasTimeline&&now>=start&&now<=end;
 const marks=hasTimeline?timelineMarks(start,end,now,chart.getWidth()):[];
 const ticks=hasTimeline?timelineTicks(start,end,weekly):[];
 const band=weekly&&hasTimeline?currentFiveHourBand(snapshot?.usage?.five_reset,!!snapshot?.usage?.primary_confirmed,start,end,now):null;
 const bandLines=band?band.map(xAxis=>({xAxis,lineStyle:{color:"#2f80ed",width:1,opacity:.85,type:"solid" as const}})):[];
 const tickLabels=quotaInteriorTicks(ticks,start,end,chart.getWidth(),weekly).filter(t=>!plan||(end-t)/(end-start)*chart.getWidth()>78).map(t=>({
  type:"text",silent:true,bottom:weekly?11:0,
  left:Math.max(3,Math.min(chart.getWidth()-38,5+(chart.getWidth()-10)*(t-start)/(end-start)-(weekly?11:9))),
  style:{text:weekly?localizedWeekday(t):
    clockLabel(t),
   fill:p.text,fontSize:9}
 }));
 const boundary=(time:number,right:boolean)=>({
  type:"text",bottom:0,...(right?{right:0}:{left:0}),
  silent:true,style:{text:plan&&right?"G 期限\n"+compactLocalDateTime(new Date(time).toISOString()):weekly?localizedWeekday(time,true):clockLabel(time),fill:plan&&right?color:p.text,fontSize:10,lineHeight:11}
 });
 chart.setOption(chartLabels({
  backgroundColor:"transparent",animation:false,
  grid:{left:5,right:5,top:6,bottom:weekly?29:20,containLabel:false},
  xAxis:{type:"time",min:hasTimeline?start:undefined,max:hasTimeline?end:undefined,
   axisLine:{show:false},splitLine:{show:!hasTimeline,lineStyle:{color:p.grid}},axisLabel:{show:!hasTimeline},axisTick:{show:false}},
  yAxis:{type:"value",min:0,max:100,interval:50,axisLabel:{show:false},axisLine:{show:false},axisTick:{show:false},splitLine:{show:!weekly,lineStyle:{color:p.grid}}},
  tooltip:{trigger:"axis",triggerOn:coarsePointer.matches?"click":"mousemove|click",showContent:false,
    axisPointer:{type:"line",snap:false,label:{show:false}}},
  series:[
   {name:"理想剩餘",type:"line",data:ideal,showSymbol:false,silent:true,lineStyle:{color,type:"dashed",width:1.5,opacity:.8}},
   {name:"實際剩餘",type:"line",data:valid?actual:[],showSymbol:false,connectNulls:false,lineStyle:{width:2.4,color},itemStyle:{color},
    markLine:hasTimeline?{symbol:["none","none"],silent:true,label:{show:false},
      lineStyle:{color:p.grid,width:1,type:"solid"},
      data:[...[...new Set([start,end,...ticks])].map(xAxis=>({xAxis,lineStyle:{color:p.grid,width:1,type:"solid" as const}})),...(weekly?budgetMarks(plan?color:undefined):[]),...bandLines,...marks,...(inWindow?[{xAxis:now,lineStyle:{color:p.text,type:"dashed",width:1}}]:[])]}:undefined,
    markArea:band?{silent:true,label:{show:false},itemStyle:{color:"rgba(47,128,237,.14)"},data:[[{xAxis:band[0]},{xAxis:band[1]}]]}:undefined}
  ],
  graphic:hasTimeline?[boundary(start,false),...tickLabels,boundary(end,true)]:!weekly&&snapshot?.signed_in?[]:[{
   type:"text",left:10,top:"45%",style:{text:
    !snapshot?.signed_in?"請先登入":
    !snapshot?.usage?.checked_at?"正在取得最新用量…":
    (now-Date.parse(snapshot.usage.checked_at)>15*60000)?"等待更新狀態…":
    weekly?"未啟動":"",fill:p.text,fontSize:11}
  }]
 }),true);
 const readout=$(id+"-readout");
 readout.dataset.defaultReadout=plan?"期限目標剩 "+Number(plan.target.toFixed(1))+"%（估）":band?"藍區：目前 5h":"";
 if(chartSelection[id]==null)setText(readout,readout.dataset.defaultReadout);
 bindChartReadout(id,chart,{start,end,series:[{label:"實際",points:valid?actual:[],ideals:ideal.slice(0,-1).map((point,i)=>[point,ideal[i+1]])}],ideal});
}
function paintHistory(id:string,dateKey:string){
 const chart=getChart(id),p=chartPalette();
 const day=new Date(dateKey+"T00:00:00");
 const following=new Date(day);following.setDate(following.getDate()+1);
 const start=day.getTime(),end=following.getTime(),now=Date.now();
 // Prepared once per data update. An old day is rendered only near the viewport.
 const windows=(historyAnalysis?.windows??[]).filter(w=>w.start<=now&&w.end>start&&w.start<end);
 const lines=historyObservationLines(samples,windows,start,end,snapshot?.settings.sampling_minutes??10);
 const weeklyWindows=(historyAnalysis?.weekly??[]).filter(w=>w.end>start&&w.start<end);
 const boundaries=windowBoundaries(windows,start,end);
 const guides=historyScheduleGuides(allRules(dateKey),start,end);
 const labels=readableBoundaries(guides.length?guides:boundaries,start,end,chart.getWidth()-12);
 const plotWidth=Math.max(1,chart.getWidth()-10);
 const graphics=labels.map(t=>({
  type:"text",silent:true,
  left:Math.max(1,Math.min(chart.getWidth()-30,5+plotWidth*(t-start)/(end-start)-14)),
  top:Math.max(0,chart.getHeight()-14),
  style:{text:clockLabel(t),fill:p.text,fontSize:9}
 }));
 const markData=[...new Set([...guides,...boundaries])].sort((a,b)=>a-b).map(t=>({
  xAxis:t,lineStyle:{type:"solid" as const,color:p.grid,width:1.3}
 }));
 const resets=timelineMarks(start,end,now,chart.getWidth());
 const palette=[["5 小時","#2f80ed"],["週用量","#e89134"],["未確認","#8d929c"]] as const;
 const weeklyIdeal=()=>weeklyWindows.map(w=>({
  name:"週用量理想",type:"line",showSymbol:false,silent:true,
  data:idealQuotaSegment(w,start,Math.min(end,now),7*24*3600000),
  lineStyle:{color:palette[1][1],type:"dashed",width:1.2,opacity:.85},
  tooltip:{show:false}
 }));
 chart.setOption(chartLabels({
  animation:false,backgroundColor:"transparent",graphic:graphics,
  title:{text:(dateKey===today()?"今天 ":dateKey===today(-1)?"昨天 ":"")+(day.getMonth()+1)+"/"+day.getDate(),left:8,top:5,textStyle:{fontSize:12,color:p.text}},
  legend:{data:palette.map(x=>x[0]),top:2,right:8,textStyle:{fontSize:10,color:p.text},itemWidth:12,itemHeight:3,icon:"rect"},
  grid:{left:5,right:5,top:24,bottom:20},
  xAxis:{type:"time",min:start,max:end,interval:6*3600000,
   axisLabel:{show:false,fontSize:9,color:p.text,hideOverlap:true,
    formatter:(v:number)=>clockLabel(v)},
   axisLine:{show:false},splitLine:{show:false},axisTick:{show:false}},
  yAxis:{type:"value",min:0,max:100,interval:50,axisLabel:{show:false},axisLine:{show:false},splitLine:{lineStyle:{color:p.grid}}},
  tooltip:{trigger:"axis",triggerOn:coarsePointer.matches?"click":"mousemove|click",showContent:false,
    axisPointer:{type:"line",snap:false,label:{show:false}}},
  series:[
   ...windows.map(w=>({
    name:w.estimated?"5 小時預估理想":"5 小時理想",type:"line",data:idealSegment(w,start,end),
    showSymbol:false,silent:true,connectNulls:false,
    lineStyle:{color:palette[0][1],type:"dashed",width:1.5,opacity:w.estimated?.65:.9},
    tooltip:{show:false}
   })),
   ...weeklyIdeal(),
   {name:"5 小時",type:"line",data:lines.active,showSymbol:false,connectNulls:false,
    lineStyle:{color:palette[0][1],width:2},itemStyle:{color:palette[0][1]},
    markLine:{symbol:["none","none"],silent:true,label:{show:false},data:[...markData,...budgetMarks(),...resets]}},
   {name:"未確認",type:"line",data:lines.idle,showSymbol:false,connectNulls:false,
    lineStyle:{color:palette[2][1],width:1.6},itemStyle:{color:palette[2][1]}},
   {name:"週用量",type:"line",data:lines.weekly,showSymbol:false,connectNulls:false,
    lineStyle:{color:palette[1][1],width:2},itemStyle:{color:palette[1][1]}}
  ]
 }),true);
 bindChartReadout(id,chart,{start,end,series:[{label:"5h",points:lines.active,ideals:windows.map(w=>idealSegment(w,start,end))},{label:"未確認",points:lines.idle},{label:"週",points:lines.weekly,ideals:weeklyWindows.map(w=>idealQuotaSegment(w,start,Math.min(end,now),7*24*3600000))}]});
}
function drawPage(name:string){
 if(!snapshot)return;
 if(name==="status"){
  const u=snapshot.usage;
  paintQuota("primary-chart",u?.five_hour,u?.five_reset,false,!!u?.primary_confirmed&&!!u.five_reset&&Date.parse(u.five_reset)>Date.now());
  paintQuota("weekly-chart",u?.weekly,u?.weekly_reset,true,true);
 }
 if(name==="history")renderVisibleHistory(true);
}
function draw(){
 for(const item of Array.from(swipeSurface.querySelectorAll<HTMLElement>(".page.visible,.page.swipe-preview")))drawPage(item.id.slice(5));
}
let calendarSelection:number|null=null,calendarSignature="";
$("calendar-toggle").onclick=()=>{
 const panel=$("reset-calendar"),open=panel.hidden;
 panel.hidden=!open;
 $("calendar-toggle").setAttribute("aria-expanded",String(open));

 if(open)renderGlobalCalendar(snapshot?.global??null);
};
function renderGlobalCalendar(global:GlobalResetSummary|null){
 if($("reset-calendar").hidden)return;
 const now=Date.now(),resets=calendarResets(global,now);
 const days=calendarRecentWeeks(global,now);
 const signature=JSON.stringify([locale(),days[0].at,calendarSelection,new Date(now).toDateString(),resets]);
 if(signature===calendarSignature)return;
 calendarSignature=signature;
 const grid=$("calendar-grid");grid.replaceChildren();
 for(const name of Array.from({length:7},(_,i)=>weekday(i))){const h=document.createElement("span");h.className="calendar-weekday";setText(h,name);grid.append(h);}
 const detail=(r:{at:number;kind:"observed"|"announced"|"overdue"})=>
  (r.kind==="observed"?"已重置 ":r.kind==="overdue"?"公告逾時 ":"公告最遲 ")+compactLocalDateTime(new Date(r.at).toISOString());
 for(const d of days){
  const el=document.createElement(d.resets.length?"button":"span");el.className="calendar-day";
  setText(el,(d.day===1||d===days[0]?(new Date(d.at).getMonth()+1)+"/":"")+String(d.day));el.classList.toggle("calendar-today",new Date(d.at).toDateString()===new Date(now).toDateString());
  if(d.resets.length){
   const observed=d.resets.some(r=>r.kind==="observed"),announced=d.resets.some(r=>r.kind==="announced"),overdue=d.resets.some(r=>r.kind==="overdue");
   el.classList.toggle("observed-reset",observed);el.classList.toggle("announced-reset",announced);el.classList.toggle("overdue-reset",overdue);
   el.classList.toggle("calendar-selected",calendarSelection===d.at);
   setAttribute(el,"title",d.resets.map(detail).join(" · "));setAttribute(el,"aria-label",d.resets.map(detail).join(" · "));
   el.onclick=()=>{calendarSelection=d.at;renderGlobalCalendar(global);};
  }
  grid.append(el);
 }
 const chosen=days.find(d=>d.at===calendarSelection);
 setText($("calendar-detail"),chosen?.resets.map(detail).join(" · ")||"點選有標記的日期查看時間");
}
let requestedLoginPage=false;
function render(){
 if(snapshot)applyLanguage(snapshot.settings.language??"system");
 renderSync();
 if(!snapshot)return;
 const s=snapshot,u=s.usage,mode=s.settings.mode;
 const authInvalid=!!s.error&&/401|重新登入|登入逾期|憑證已失效|sign in again|credentials are incomplete/i.test(s.error);
 if(s.signed_in)markLoginIntroduced();
 if(!s.signed_in||authInvalid){if(!requestedLoginPage){requestedLoginPage=true;showPage("settings");}}else{requestedLoginPage=false;}
 const updating=refreshing||!!s.refresh_in_progress;
 const account=$("account");
 account.hidden=s.signed_in&&!authInvalid&&!s.error;
 setText(account,!s.signed_in?"請前往設定登入":authInvalid?"登入已失效，請重新登入":
  s.error?"更新失敗，保留上次採樣":"");
 ($("check") as HTMLButtonElement).disabled=updating||!s.signed_in;
 setText($("primary-percent"),percent(u?.five_hour));
 setText($("weekly-percent"),percent(u?.weekly));
 setText($("primary-deviation"),deviationLabel(quotaDeviation(u?.five_hour,u?.checked_at,u?.five_reset,FIVE_HOUR_MS,!!u?.primary_confirmed)));
 const globalPlan=globalQuotaPlan(s.global,u?.weekly_reset,u?.weekly,Date.now(),u?{used:u.five_hour,reset:u.five_reset,confirmed:u.primary_confirmed}:undefined);
 setText($("weekly-title"),globalPlan?"Global Reset":"週用量");
 document.querySelector(".weekly-quota")?.classList.toggle("global-target",!!globalPlan);
 setText($("weekly-deviation"),globalPlan?"":deviationLabel(quotaDeviation(u?.weekly,u?.checked_at,u?.weekly_reset,7*24*3600000,true)));
 setText($("status-next"),mode==="off"?"已關閉 · 尚未排程":
   (mode==="auto"?"Reset 後自動 · ":"錨點＋接續 · ")+(s.next?fdate(new Date(s.next.at*1000).toISOString())+" · "+s.next.reason:"尚未排程"));
 const confirmed=!!u?.primary_confirmed&&!!u.five_reset&&new Date(u.five_reset).getTime()>Date.now();
 const checkedAt=u?.checked_at?Date.parse(u.checked_at):0;
 const stale=!Number.isFinite(checkedAt)||checkedAt<=0||Date.now()-checkedAt>15*60000;
 setText($("trigger-preview"),!s.signed_in?"請先登入":
   stale?(u?.checked_at?"上次採樣 "+fdate(u.checked_at)+" · 請更新狀態":"尚無最新用量 · 請更新狀態"):
   confirmed?"5h 視窗已確認啟動 · 下次可開始："+fdate(u?.five_reset):
   "5h 尚未確認啟動 · 可立即開始（目前重置時間可能只是預估）");
 const triggerButton=$("trigger") as HTMLButtonElement;
 triggerButton.hidden=confirmed||!s.signed_in;
 triggerButton.disabled=!s.signed_in||stale||confirmed||!u?.allowed||u?.weekly===100||updating;
 const credits=s.credits;const active=activeCreditsByExpiry(credits?.available??[]);const available=active.length;
 const banked=bankedResetEligibility(u);
 setText($("reset-title"),"Banked Reset ×"+available+(s.armed?" · 待命":""));
 setText($("reset-action"),s.signed_in&&!stale&&banked.eligible?"使用 Banked Reset":"管理 Banked Reset");
 ($("reset-action") as HTMLButtonElement).hidden=available<=0&&!s.armed;
 const bankedNote=stale?"用量尚未更新，立即使用前須取得最新用量":
  !banked.known?"目前缺少可核對的用量資料":
  !banked.eligible?"適用額度需低於 80% 剩餘":"";
 const emptyBanked=available===0&&!s.armed;
 $("banked-card").classList.toggle("banked-empty",emptyBanked);
 $("banked-card").classList.toggle("banked-needed",bankedResetNeedsAttention(u,available,s.signed_in&&!stale));
 $("reset-expiry").hidden=emptyBanked;
 setText($("reset-expiry"),(s.armed?"用盡後自動重置\n":"")+
  (active.length?active.map((c,i)=>(i+1)+". 到期 "+fdate(c.expires_at)+" · 剩 "+bankedCountdown(c.expires_at)).join("\n"):
   "目前沒有有效的 Banked Reset")+(available&&bankedNote?"\n"+bankedNote:""));
 const global=s.global;
 const globalCard=globalResetCard(global);
 setText($("global-reset"),globalCard.last);
 setText($("global-reset-source"),globalCard.announcement);
 $("global-reset-source").hidden=!globalCard.announcement;
 setText($("global-countdown"),globalCard.countdown);
 $("global-countdown").hidden=!globalCard.countdown;
 $("global-countdown").classList.toggle("overdue",globalCard.overdue);
 setAttribute($("global-countdown"),"title",globalCard.overdue?"公告已逾時，尚待確認":"");
 renderGlobalCalendar(global);
 ($("mode") as HTMLSelectElement).value=mode;
 const policy=s.settings.missed_anchor_policy??"next_slot";
 ($("missed-policy") as HTMLSelectElement).value=policy;
 $("missed-policy-block").hidden=mode!=="custom";
 setText($("missed-policy-hint"),policy==="at_reset"
  ?"錨點若已被其他有效 5h 視窗占用，等該視窗重置後立即補啟動，接著依實際 5h 重置時間繼續接續。":
  policy==="next_slot"
   ?"錨點失敗時保留今天排程：例如 06:00 失敗，11:00 補開始，之後在 16:00、21:00 依實際重置時間接續。若 11:00 仍有有效視窗，先等它結束。"
   :"錨點失敗時取消該次錨點當日的所有後續接續，等下一個錨點再開始。");
 setText($("alarm"),s.next?fdate(new Date(s.next.at*1000).toISOString())+" · "+s.next.reason:"尚未排程");
 setText($("schedule-preview"),mode==="off"?"排程已關閉":mode==="auto"?"下一次以目前用量重置時間為基準":
  s.next?.kind==="recovery"?"今日補接續："+fdate(new Date(s.next.at*1000).toISOString())+" · 後續自動 "+s.next.auto_count+" 次":
  s.next?.kind==="chain"?"依實際重置時間接續："+fdate(new Date(s.next.at*1000).toISOString()):
   s.next?.kind==="resume"?"首次接續："+fdate(new Date(s.next.at*1000).toISOString())+" · 後續 "+s.next.auto_count+" 次":
   "下一錨點："+(s.next?fdate(new Date(s.next.at*1000).toISOString()):"尚未排程"));
 setText($("weekly-summary"),s.settings.rules.filter(r=>r.enabled).map(r=>ruleLabel(r,true)).join("\n")||"沒有錨點");
 for(const [key,date,output] of [["today",today(0),"today-summary"],["tomorrow",today(1),"tomorrow-summary"]] as const){
  const over=s.settings.overrides[date];
   setText($(output),over?.enabled?
    [over.resume_auto_count!=null?"首次接續（依實際 5h 重置）＋後續 "+over.resume_auto_count+" 次":"",
     ...over.rules.filter(r=>r.enabled).map(r=>ruleLabel(r,false))]
      .filter(Boolean).join("\n")||"覆寫：當天不觸發":"使用每週預設");
 }
 setText($("settings-account"),loginInProgress?"請在系統瀏覽器完成 ChatGPT 登入與授權，再返回此 App（最長 5 分鐘）。":
   loginFailure?"登入未完成："+loginFailure+"\n可按「重新登入」再試一次。":
   s.signed_in?(authInvalid?"登入已失效，請重新登入":"已登入 · "+(u?.plan??"—")+(u?.checked_at?"\n上次採樣 "+fdate(u.checked_at):"")):"尚未登入 · 使用 ChatGPT 帳號授權後即可取得用量。");
 ($("login") as HTMLButtonElement).disabled=loginInProgress;
 setText($("login"),loginInProgress?"等待登入…":(authInvalid||loginFailure)?"重新登入":s.signed_in?"重新登入":"登入 ChatGPT");
 ($("logout") as HTMLButtonElement).hidden=!s.signed_in;
 ($("logout") as HTMLButtonElement).disabled=loginInProgress;
 ($("sample") as HTMLSelectElement).value=String(s.settings.sampling_minutes);
 ($("theme") as HTMLSelectElement).value=s.settings.theme;
 ($("language") as HTMLSelectElement).value=language;
 ($("native-toggle") as HTMLInputElement).checked=s.settings.native_notify_enabled;
 renderNotificationStatus();
 const topic=$("ntfy") as HTMLInputElement;
 if(document.activeElement!==topic){topic.value=s.settings.ntfy_topic;}
 setText($("ntfy-status"),s.settings.ntfy_topic?(s.ntfy_status||"尚未測試"):"未設定");
 ($("ntfy-test") as HTMLButtonElement).disabled=!s.settings.ntfy_topic;
 ($("ntfy-copy") as HTMLButtonElement).disabled=!topic.value;
 if(theme!==s.settings.theme){applyTheme(s.settings.theme);}
 if(s.error){
  if(s.error!==lastDisplayedError){lastDisplayedError=s.error;toast(s.error);}
 }else{lastDisplayedError="";}
 renderEvents();
 draw();
}
function renderEvents(){
 const box=$("event-list");box.replaceChildren();
 const feed=buildHistoryFeed(samples,resetHistoryEvents(events,snapshot?.global?.last_reset_at,Date.now()),Date.now());
 const append=(item:{at:string;kind:"event"|"sample";detail:string})=>{
  const line=document.createElement("div");
  line.className="event-item";
  setText(line,fdate(item.at)+" · "+item.detail);
  box.append(line);
 };
 const summary=document.createElement("div");
 summary.className="event-item";
 setText(summary,feed.latest?
  "最近採樣 "+fdate(feed.latest.at)+" · 5h "+percent(feed.latest.five_hour)+" · 週 "+percent(feed.latest.weekly):
  "尚無用量採樣");
 box.append(summary);
 for(const item of feed.recent)append(item);
 if(!feed.recent.length){
  const note=document.createElement("div");note.className="event-item";
  setText(note,"近 48 小時沒有重大事件或明顯用量變化");
  box.append(note);
 }
 const toggle=(label:string,active:boolean,callback:()=>void)=>{
  const button=document.createElement("button");
  button.type="button";button.className="history-toggle";
  setText(button,(active?"收起":"顯示")+label);
  button.onclick=()=>{
   const scroll=box.scrollTop;callback();renderEvents();box.scrollTop=scroll;
  };
  box.append(button);
 };
 if(feed.archive.length){
  toggle("較早事件／變化（"+feed.archive.length+"）",expandedHistory,()=>expandedHistory=!expandedHistory);
  if(expandedHistory)for(const item of feed.archive.slice(0,100))append(item);
 }
 if(feed.details.length){
  toggle("採樣明細（"+feed.details.length+"）",expandedSamples,()=>expandedSamples=!expandedSamples);
  if(expandedSamples)for(const item of feed.details.slice(0,100))append(item);
 }
}
async function load(){
 try{
  snapshot=await call<Snapshot>("get_snapshot");
  render();
 }catch(e){toast(String(e));}
}
// Read one consistent snapshot (including quota samples and events) over one IPC call.
async function loadLocalState(){
 const cached=await call<LocalState>("get_local_state");
 snapshot=cached.snapshot;
 samples=chronological(cached.history);
 events=cached.events;
 render();
}
async function refresh(){
 if(refreshing||snapshot?.refresh_in_progress||!snapshot?.signed_in)return false;
 refreshing=true;
 closeToast();render();
 let success=true;
 try{await call("refresh");}
 catch(e){success=false;toast("更新失敗："+String(e));}
 finally{
  // Native refresh also performs relay exchange. Always reread merged history
  // and the coordinator result, even if official quota refresh itself failed.
  try{await loadLocalState();}catch(e){success=false;toast("讀取狀態失敗："+String(e));await load();}
  await refreshSyncStatus(false,true);
  refreshing=false;render();
 }
 return success;
}
async function refreshIfStale(){
 if(document.hidden||loginInProgress||refreshing||!snapshot?.signed_in||snapshot.refresh_in_progress)return;
 const checked=snapshot?.usage?.checked_at?Date.parse(snapshot.usage.checked_at):0;
 const now=Date.now();
 if(Number.isFinite(checked)&&checked>0&&now-checked<Math.max(90_000,snapshot.settings.sampling_minutes*60_000))return;
 if(now-lastForegroundRefresh<Math.max(90_000,(snapshot?.settings.sampling_minutes??10)*60_000))return;
 lastForegroundRefresh=now;
 await refresh();
}
const foregroundUpdate=()=>{if(!document.hidden){
 if($("page-settings").classList.contains("visible"))void checkAlarmPolicy();
 void loadLocalState().then(async()=>{await refreshIfStale();await refreshCoordinationIfStale();}).catch(()=>{});
}};
document.addEventListener("visibilitychange",foregroundUpdate);
window.addEventListener("focus",foregroundUpdate);
$("check").onclick=refresh;
$("open-global-reset-source").onclick=async()=>{try{await call("open_global_reset_source");}catch{toast("無法開啟 codex-reset.com");}};
$("trigger").onclick=async()=>{
 if(!confirm(t("將發送最小 Codex 請求，嘗試開始新的 5h 視窗；若已有有效視窗，不會重新開始，且可能消耗用量。確定送出？")))return;
 const button=$("trigger") as HTMLButtonElement;
 button.disabled=true;
 try{
  const result=await call<"started"|"unchanged"|"pending">("manual_trigger");
  await loadLocalState();
  if(result==="started")toast("已確認建立新的 5h 視窗");
  else if(result==="unchanged")toast("Codex 請求已完成，但官方 5h 重置時間未改變；沒有重新開始新視窗");
  else toast("Codex 請求已完成；目前尚無法確認新的 5h 視窗，請稍後更新狀態");
 }catch(e){toast("Codex 請求未完成："+String(e));await loadLocalState();}
 finally{if(snapshot)render();}
};
let selectedBankedCredit:Credit|undefined;
$("reset-action").onclick=()=>{
 const s=snapshot;if(!s)return;
 const credit=nearestCredit(s.credits?.available??[]);
 selectedBankedCredit=credit;
 const eligibility=bankedResetEligibility(s.usage);
 const checkedAt=s.usage?.checked_at?Date.parse(s.usage.checked_at):0;
 const fresh=Number.isFinite(checkedAt)&&checkedAt>0&&Date.now()-checkedAt<=15*60000;
 const canRedeem=!!credit&&s.signed_in&&fresh&&eligibility.eligible;
 setText($("reset-dialog-title"),"使用 Banked Reset（一次一張）");
 const quotaText="目前額度：5h 剩餘 "+bankedQuotaLabel(eligibility.fiveRemaining)+
  "，每週剩餘 "+bankedQuotaLabel(eligibility.weeklyRemaining)+"。";
 const effects="使用後，符合方案範圍的已用額度會補回 100%；尚未使用的剩餘額度不會疊加。" +
  "已是 100% 的額度不會重新開始，其他重置週期與下次自動重置時間可能改變。";
 const reason=!fresh?"目前顯示的是舊資料，請先更新狀態。":
  !eligibility.known?"尚未取得有效用量，請先更新狀態。":
  !eligibility.eligible?"目前無須重置：OpenAI 要求至少一項適用額度剩餘低於 80%。Banked Reset 不會因此被扣除。":"符合官方手動重置條件。";
 setText($("reset-dialog-desc"),"每次只使用最早到期的一張 Banked Reset。\n"+
  quotaText+"\n"+effects+"\n"+reason+
  (eligibility.fiveCovered?"":"\n目前方案只涵蓋每週額度。")+
  (credit?"\n本次使用：到期 "+fdate(credit.expires_at)+" · 剩 "+bankedCountdown(credit.expires_at):"\n目前沒有有效的 Banked Reset"));
 setText($("reset-arm"),s.armed?"取消待命":"用盡後自動使用一次");
 ($("reset-arm") as HTMLButtonElement).disabled=(!s.armed&&!credit)||!syncPlanEditable();
 setAttribute($("reset-arm"),"title",syncPlanEditable()?"":"請在主要裝置調整自動重置設定");
 ($("reset-exhausted") as HTMLButtonElement).disabled=!canRedeem||!(s.usage?.five_hour===100||s.usage?.weekly===100||s.usage?.limit_reached);
 ($("reset-now") as HTMLButtonElement).disabled=!canRedeem;
 ($("reset-dialog") as HTMLDialogElement).showModal();
};
const resetDialog=$("reset-dialog") as HTMLDialogElement;
resetDialog.addEventListener("click",event=>{
 if(event.target!==resetDialog)return;
 const rect=resetDialog.getBoundingClientRect();
 if(event.clientX<rect.left||event.clientX>rect.right||event.clientY<rect.top||event.clientY>rect.bottom)resetDialog.close();
});
$("reset-cancel").onclick=()=>resetDialog.close();
$("reset-arm").onclick=async()=>{if(!syncPlanEditable()){toast("請在主要裝置調整自動重置設定");return;}try{await call("toggle_banked_armed",{creditId:selectedBankedCredit?.id??null});($("reset-dialog") as HTMLDialogElement).close();await load();if(snapshot?.armed)await refresh();}catch(e){toast(String(e));}};
for(const [id,partial] of [["reset-exhausted",false],["reset-now",true]] as const){
 $(id).onclick=async()=>{
  const credit=selectedBankedCredit;
  if(!credit){toast("目前沒有已選取的有效 Banked Reset，請重新開啟管理畫面");return;}
  const status=bankedResetEligibility(snapshot?.usage);
  if(!status.eligible){toast("目前不需要重置：適用額度必須低於 80% 剩餘");return;}
  const warning="即將消耗一張 Banked Reset（到期 "+fdate(credit.expires_at)+"）。\n"+
   "目前：5h 尚餘 "+bankedQuotaLabel(status.fiveRemaining)+"、每週尚餘 "+bankedQuotaLabel(status.weeklyRemaining)+"。\n"+
   "未用完的額度不會累加；重置可能使目前週期提前結束，並改變下次自動重置時間。此操作無法復原。\n"+
   (partial?"確認現在使用？":"確認立即重置已用盡的用量？");
  if(!confirm(t(warning)))return;
  try{await call("banked_reset",{allowPartial:partial,creditId:credit.id});($("reset-dialog") as HTMLDialogElement).close();toast("Banked Reset 已執行");await refresh();}
  catch(e){toast("Banked Reset 未完成："+String(e));}
 };
}
$("apply-mode").onclick=async()=>{
 if(!snapshot)return;
 const mode=($("mode") as HTMLSelectElement).value as Mode;
 if(mode!=="off"&&!confirm(t("啟用自動排程後，會依設定自動發送消耗用量的請求。確定啟用？")))return;
 try{await call("save_settings",{settings:{...snapshot.settings,mode}});toast("排程模式已更新");await load();}
 catch(e){toast(String(e));}
};
async function settingsPatch(patch:Partial<Settings>){
 if(!snapshot)return;
 try{snapshot=await call<Snapshot>("save_settings",{settings:{...snapshot.settings,...patch}});render();}
 catch(e){toast(String(e));}
}
function applyLanguage(value:unknown){
 const next=languagePreference(value),resolved=resolveLocale(next,navigator.language);
 language=next;
 try{localStorage.setItem("codexcredits-language",next);}catch{}
 if(locale()!==resolved){setLocale(resolved,app);if(snapshot){draw();renderEvents();renderGlobalCalendar(snapshot.global);}}
}
window.addEventListener("languagechange",()=>{if(language==="system"){applyLanguage(language);render();}});
$("language").onchange=async()=>{
 const next=languagePreference(($("language") as HTMLSelectElement).value);
 if(!snapshot)return;
 try{snapshot=await call<Snapshot>("set_ui_language",{language:next});render();}
 catch(e){render();toast(String(e));}
};
$("theme").onchange=()=>{void settingsPatch({theme:($("theme") as HTMLSelectElement).value});};
$("missed-policy").onchange=()=>{
 void settingsPatch({missed_anchor_policy:($("missed-policy") as HTMLSelectElement).value as MissedPolicy});
};
$("native-toggle").onchange=async()=>{
 const enabled=($("native-toggle") as HTMLInputElement).checked;
 if(enabled&&notificationPermission===false){
  try{notificationPermission=(await requestPermission())==="granted";}
  catch(e){notificationPermissionError=String(e);}
 }
 await settingsPatch({native_notify_enabled:enabled});
 await refreshNotificationPermission();
};
$("native-permission").onclick=async()=>{
 try{notificationPermission=(await requestPermission())==="granted";notificationPermissionError="";}
 catch(e){notificationPermissionError=String(e);}
 renderNotificationStatus();
};

$("sample").onchange=()=>{void settingsPatch({sampling_minutes:Number(($("sample") as HTMLSelectElement).value)});};
async function startLogin(){
 if(loginInProgress)return;
 markLoginIntroduced();loginInProgress=true;loginFailure="";showPage("settings");render();
 try{
  snapshot=await call<Snapshot>("login_with_chatgpt",{uiLocale:locale()});
  loginInProgress=false;render();showPage("status");
  // A successful authorization is independent of the next quota fetch.
  if(await refresh())toast("登入成功");
 }catch(e){loginFailure=String(e);showPage("settings");toast("登入未完成："+loginFailure);}
 finally{loginInProgress=false;render();}
}
$("login").onclick=()=>void startLogin();
$("logout").onclick=async()=>{if(!confirm(t("登出 ChatGPT 並關閉自動排程？")))return;
 try{markLoginIntroduced();loginFailure="";await call("sign_out");await load();showPage("settings");toast("已登出；排程已關閉");}
 catch(e){toast(String(e));}
};
$("ntfy-new").onclick=async()=>{
 const el=$("ntfy") as HTMLInputElement;
 if(el.value&& !confirm(t("更換 ntfy topic 後，舊網址訂閱端不再收到通知。確定建立新 Topic？")))return;
 const bytes=new Uint8Array(16);crypto.getRandomValues(bytes);
 el.value="https://ntfy.sh/codex-"+Array.from(bytes,b=>b.toString(16).padStart(2,"0")).join("");
 await settingsPatch({ntfy_topic:el.value});toast("已建立並儲存專屬 ntfy topic");
};
$("ntfy-save").onclick=async()=>{
 const value=($("ntfy") as HTMLInputElement).value.trim();
 await settingsPatch({ntfy_topic:value});toast(value?"ntfy 網址已儲存":"ntfy 已關閉");
};
$("ntfy-test").onclick=async()=>{
 try{toast(await call<string>("ntfy_test"));await load();}
 catch(e){toast("ntfy 發送失敗："+String(e));}
};
$("ntfy-copy").onclick=async()=>{
 const value=($("ntfy") as HTMLInputElement).value.trim();if(!value)return;
 try{await navigator.clipboard.writeText(value);toast("已複製 ntfy URL");}
 catch(e){toast("複製失敗："+String(e));}
};
function cloned(r:Rule):Rule{return {...r,days:[...r.days]};}
function minAllowedTime(date:string){
 const begin=new Date(date+"T00:00:00").getTime();
 const end=new Date(date+"T00:00:00");end.setDate(end.getDate()+1);
 const q=snapshot?.usage;
 const reset=q?.primary_confirmed&&q.five_reset?Date.parse(q.five_reset):0;
  const reserved=(snapshot?.projected_busy_until??0)*1000;
  const next=snapshot?.next;
  const nextAt=(next?.at??0)*1000;
  // Tomorrow's restriction also accounts for an anchor scheduled later today.
  // This is a forecast; it is replaced by confirmed quota data after execution.
  const predicted=next && ["anchor","recovery","resume"].includes(next.kind)
     && nextAt>Date.now() && nextAt<begin
     ?nextAt+(next.auto_count+1)*FIVE_HOUR_MS:0;
  const earliest=Math.max(begin,Date.now()+1000,Number.isFinite(reset)?reset+15000:0,reserved>0?reserved+15000:0,predicted>0?predicted+15000:0);
 if(earliest>=end.getTime())return "";
 return new Date(Math.ceil(earliest/60000)*60000).toTimeString().slice(0,5);
}
function maxResumeCount(date:string,at:number){
 let next=Number.POSITIVE_INFINITY;
 const first=new Date(date+"T00:00:00");
 for(let offset=0;offset<=8;offset++){
  const d=new Date(first);d.setDate(first.getDate()+offset);
  const dateKey=[d.getFullYear(),String(d.getMonth()+1).padStart(2,"0"),String(d.getDate()).padStart(2,"0")].join("-");
   for(const rule of dateKey===date&&editing!=="weekly"?draft:allRules(dateKey)){
   if(rule.start_kind==="resume")continue;
   const trigger=new Date(d);trigger.setHours(rule.hour,rule.minute,0,0);
   if(trigger.getTime()>at)next=Math.min(next,trigger.getTime());
  }
 }
 return Number.isFinite(next)?Math.max(0,Math.min(6,Math.floor((next-at+60000)/FIVE_HOUR_MS)-1)):6;
}
function configureDayResume(){
 const weekly=editing==="weekly",date=today(editing==="today"?0:1);
 const block=$("day-resume-row");block.hidden=weekly||!overrideOn;
 const check=$("day-resume") as HTMLInputElement;check.checked=resumeAutoCount!==null;
 const count=$("day-resume-count") as HTMLSelectElement;count.replaceChildren();
 const min=minAllowedTime(date);
 const proposed=min?new Date(date+"T"+min+":00").getTime():NaN;
 const max=Number.isFinite(proposed)?maxResumeCount(date,proposed):0;
 for(let i=0;i<=max;i++){const opt=new Option("",String(i));setText(opt,i+" 次");count.add(opt);}
 if(resumeAutoCount!==null){resumeAutoCount=Math.min(resumeAutoCount,max);count.value=String(resumeAutoCount);}
 count.disabled=resumeAutoCount===null||!min;
 check.disabled=!min;
 const q=snapshot?.usage;
  const reserved=snapshot?.projected_busy_until;
  setText($("day-resume-hint"),(q?.primary_confirmed&&q.five_reset?"目前 5h 視窗結束："+fdate(q.five_reset)+"。":"尚無已確認的 5h 視窗。")+
    (reserved&&reserved*1000>(q?.five_reset?Date.parse(q.five_reset):0)+60000?" 含既有跨日接續，預估占用至 "+fdate(new Date(reserved*1000).toISOString())+"。":"")+
    (min?" 此日最早 "+min+" 可開始；最多後續 "+max+" 次。實際時間依官方用量重算。":" 該日目前沒有可觸發的時間。"));
}
function editDate(key:"weekly"|"today"|"tomorrow"){
 if(!snapshot)return;
 editing=key;
 const date=key==="today"?today(0):key==="tomorrow"?today(1):null;
 const ov=date?snapshot.settings.overrides[date]:null;
 draft=(date?(ov?.rules??[]):snapshot.settings.rules).map(cloned);
 resumeAutoCount=date?(ov?.resume_auto_count??null):null;
 overrideOn=date?(ov?.enabled??false):false;
 setText($("rule-title"),key==="weekly"?"每週預設":(key==="today"?"今天":"明天")+" · "+date);
 $("override-wrap").hidden=!date;$("override-hint").hidden=!date;
 ($("override-checkbox") as HTMLInputElement).checked=overrideOn;
 $("rule-recommended").hidden=!!date;
 drawRuleEditor();
 ($("rule-dialog") as HTMLDialogElement).showModal();
}
$("weekly-edit").onclick=()=>editDate("weekly");
$("today-edit").onclick=()=>editDate("today");
$("tomorrow-edit").onclick=()=>editDate("tomorrow");
$("rule-cancel").onclick=()=>($("rule-dialog") as HTMLDialogElement).close();
$("override-checkbox").onchange=()=>{overrideOn=($("override-checkbox") as HTMLInputElement).checked;drawRuleEditor();};
$("day-resume").onchange=()=>{
 resumeAutoCount=($("day-resume") as HTMLInputElement).checked?0:null;

 drawRuleEditor();
};
$("day-resume-count").onchange=()=>{resumeAutoCount=Number(($("day-resume-count") as HTMLSelectElement).value);drawRuleEditor();};
function maxSafe(rule:Rule,rules:Rule[],weekly:boolean){
 if(!rule.enabled)return 0;
 if(rule.start_kind==="resume")return 6;
 const period=weekly?10080:1440;
 const starts:number[]=[];
 for(const r of rules.filter(r=>r.enabled&&r.start_kind!=="resume")){
  for(let day=0;day<(weekly?7:1);day++){
   if(weekly&&!r.days[day])continue;
   starts.push(day*1440+r.hour*60+r.minute);
  }
 }
 let min=Infinity;
 for(let day=0;day<(weekly?7:1);day++){
  if(weekly&&!rule.days[day])continue;
  const time=day*1440+rule.hour*60+rule.minute;
  for(const start of starts){
   let gap=(start-time+period)%period;if(gap===0)gap=period;
   min=Math.min(min,gap);
  }
 }
 const periodic=Number.isFinite(min)?Math.max(0,Math.min(6,Math.floor(min/300)-1)):3;
 if(weekly)return periodic;
 const date=today(editing==="today"?0:1);
 const first=new Date(date+"T"+hhmm(rule)+":00").getTime();
 return Math.min(periodic,maxResumeCount(date,first));
}
function drawRuleEditor(){
 configureDayResume();
 const list=$("rule-list");list.replaceChildren();
 const weekly=editing==="weekly";
 list.classList.toggle("disabled-rules",!weekly&&!overrideOn);
 for(const rule of draft){
  const card=document.createElement("div");card.className="rule-card";
  const top=document.createElement("div");top.className="rule-top";
  const enabled=document.createElement("label");enabled.className="check";
  const checkbox=document.createElement("input");checkbox.type="checkbox";checkbox.checked=rule.enabled;
  checkbox.onchange=()=>{rule.enabled=checkbox.checked;drawRuleEditor();};
  enabled.append(checkbox,textNode("啟用"));top.append(enabled);
  const type=document.createElement("select");type.className="rule-kind";
  (type.innerHTML='<option value="anchor">固定錨點</option><option value="resume">5h 接續</option>',localizeMarkup(type));
  type.value=rule.start_kind??"anchor";
  type.onchange=()=>{rule.start_kind=type.value as "anchor"|"resume";if(type.value==="resume")rule.auto_count=0;drawRuleEditor();};
  if(weekly)top.append(type);
  const time=document.createElement("input");time.type="time";time.value=hhmm(rule);time.className="time-input";
  time.hidden=rule.start_kind==="resume";
  if(!weekly){const min=minAllowedTime(today(editing==="today"?0:1));time.min=min;time.disabled=!min;}
  time.onchange=()=>{const [h,m]=time.value.split(":").map(Number);rule.hour=h;rule.minute=m;drawRuleEditor();};top.append(time);
  const del=document.createElement("button");setText(del,"×");del.className="delete-rule";
  del.onclick=()=>{draft=draft.filter(x=>x!==rule);drawRuleEditor();};top.append(del);card.append(top);
  const chain=document.createElement("div");chain.className="rule-chain";
  const label=document.createElement("label");setText(label,"後續自動");
  const count=document.createElement("select");
  const maximum=maxSafe(rule,draft,weekly);
  for(let i=0;i<=6;i++){
   const option=document.createElement("option");option.value=String(i);setText(option,i+" 次");
   option.disabled=i>maximum;count.append(option);
  }
  count.value=String(Math.min(rule.auto_count,maximum));rule.auto_count=Number(count.value);
  count.onchange=()=>{rule.auto_count=Number(count.value);drawRuleEditor();};
  chain.append(label,count);chain.hidden=rule.start_kind==="resume";card.append(chain);
  if(weekly){
   const days=document.createElement("div");days.className="rule-days";
   Array.from({length:7},(_,i)=>weekday((i+1)%7)).forEach((text,i)=>{
    const day=document.createElement("label");day.className="day";
    const cb=document.createElement("input");cb.type="checkbox";cb.checked=rule.days[i];
    cb.onchange=()=>{rule.days[i]=cb.checked;drawRuleEditor();};
    day.append(cb,textNode(text));days.append(day);
   });card.append(days);
  }
  const preview=document.createElement("p");preview.className="note";
  setText(preview,rule.start_kind==="resume"?"依當日有效的 5h 重置時刻持續接續；不固定每日時刻":
  "預估："+ruleLabel(rule,false)+(rule.auto_count>=maximum&&maximum>0?" · 已達此錨點安全上限":""));
  card.append(preview);list.append(card);
 }
 if(!draft.length&&resumeAutoCount===null){const p=document.createElement("p");p.className="note";setText(p,"沒有錨點。");list.append(p);}
 ($("rule-add") as HTMLButtonElement).disabled=!weekly&&!overrideOn;
}
$("rule-add").onclick=()=>{
  const min=editing==="weekly"?"":minAllowedTime(today(editing==="today"?0:1));
  if(editing!=="weekly"&&!min){toast("該日已沒有可啟動的時段");return;}
  const minMinute=min?Number(min.slice(0,2))*60+Number(min.slice(3)):0;
  const base=draft.at(-1);
  if(!base&&resumeAutoCount!==null&&minMinute+300>=1440){
   toast("首次接續後的下一個固定錨點已跨日，今天無法再新增。");return;
  }
  const baseMinute=base?base.hour*60+base.minute+300:
    resumeAutoCount!==null&&editing!=="weekly"?minMinute+300:360;
 let result:Rule|undefined;
 for(let i=0;i<288;i++){
  const t=(baseMinute+5*i)%1440;
  if(editing!=="weekly"&&t<minMinute)continue;
  const candidate:Rule={id:crypto.randomUUID(),enabled:true,days:[true,true,true,true,true,true,true],
   hour:Math.floor(t/60),minute:t%60,auto_count:0,start_kind:"anchor"};
  if(maxSafe(candidate,[...draft,candidate],editing==="weekly")>=0){
   const overlaps=draft.some(x=>x.enabled&&x.start_kind!=="resume"&&Math.min(Math.abs(x.hour*60+x.minute-t),1440-Math.abs(x.hour*60+x.minute-t))<300);
   if(!overlaps){result=candidate;break;}
  }
 }
 if(!result){toast("目前排程已沒有可容納完整 5 小時視窗的新錨點");return;}
 draft.push(result);drawRuleEditor();
};
$("rule-recommended").onclick=()=>{draft=[{id:crypto.randomUUID(),enabled:true,days:[true,true,true,true,true,true,true],hour:6,minute:0,auto_count:3}];drawRuleEditor();};
$("rule-save").onclick=async()=>{
 if(!snapshot)return;
 const weekly=editing==="weekly";
  const rules=draft.map(cloned);
 if(rules.some(r=>!r.enabled?false:r.auto_count>maxSafe(r,rules,weekly))){
  toast("存在小於 5 小時的錨點衝突，請修正");return;
 }
  if(!weekly&&overrideOn){
   const date=today(editing==="today"?0:1),min=minAllowedTime(date);
   const active=rules.filter(r=>r.enabled&&r.start_kind!=="resume");
   if((!min&&(resumeAutoCount!==null||active.length>0)) || (min&&active.some(r=>hhmm(r)<min))){
    toast("此日期的排程不可早於目前 5h 視窗（含跨日接續）結束時間。");return;
   }
   if(resumeAutoCount!==null&&min){
    const begin=new Date(date+"T"+min+":00").getTime();
    const first=Math.min(...active.map(r=>new Date(date+"T"+hhmm(r)+":00").getTime()));
    if(Number.isFinite(first)&&first-begin<FIVE_HOUR_MS-60000){
     toast("首次接續需要完整 5 小時視窗，請延後下一個固定錨點。");return;
    }
    if(resumeAutoCount>maxResumeCount(date,begin)){
     toast("後續接續次數超過下一錨點前可用的視窗數。");return;
    }
   }
  }
  if(weekly){
  for(let day=0;day<7;day++){
   const applicable=rules.filter(r=>r.enabled&&r.days[day]);
   if(applicable.some(r=>r.start_kind==="resume")&&applicable.length>1){
    toast("同一天不能同時設定持續接續與固定錨點，請先調整星期。");return;
   }
  }
 }
 const settings:Settings={...snapshot.settings};
 if(weekly){settings.rules=rules;}
 else{settings.overrides={...settings.overrides,[today(editing==="today"?0:1)]:{enabled:overrideOn,rules,resume_auto_count:overrideOn?resumeAutoCount:null}};}
 try{await call("save_settings",{settings});($("rule-dialog") as HTMLDialogElement).close();await load();toast("排程設定已儲存");}
 catch(e){toast("無法儲存排程："+String(e));}
};
window.addEventListener("resize",resizeVisibleCharts);
const obs=new ResizeObserver(resizeVisibleCharts);
obs.observe($("app"));
void listen("credits:updated",()=>{
 void loadLocalState().catch(e=>toast("本機用量同步失敗："+String(e)));
 void refreshSyncStatus();
});
type LocalState={snapshot:Snapshot;history:Sample[];events:Event[]};
async function initialize(){
 void loadVersion();
 void refreshSyncStatus();
 // One local IPC restores the saved snapshot, samples, and events before online refresh.
 try{await loadLocalState();void refreshCoordinationIfStale();}
 catch(e){toast("讀取本機資料失敗："+String(e));}
 requestAnimationFrame(()=>{resizeVisibleCharts();draw();});
 await refreshNotificationPermission();
 // Clean installations begin the browser authorization once; cancellation,
 // logout, expiry and subsequent launches never open a browser in a loop.
 if(snapshot&&!snapshot.signed_in&&!snapshot.usage&&!samples.length&&!events.some(e=>e.kind==="login"||e.kind==="logout")&&!loginIntroduced()){
  markLoginIntroduced();
  void startLogin();
 }else if(snapshot)markLoginIntroduced();
}
void initialize();
// Refresh the local expiry countdown even when quota polling is idle.
setInterval(()=>{
 if(snapshot)render();
 if(!document.hidden){void loadLocalState().then(()=>refreshIfStale()).catch(()=>{});void refreshSyncStatus();}
},60_000);
