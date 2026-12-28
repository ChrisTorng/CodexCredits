MOCK = r"""
(() => {
 const android=/Android/.test(navigator.userAgent);
 const platform=android?'android':'desktop';
 const settings={mode:'off',missed_anchor_policy:'next_slot',sampling_minutes:10,retention_days:30,rules:[],overrides:{},ntfy_topic:'',theme:'system',native_notify_enabled:false,language:'system'};
 settings.language=localStorage.getItem('test-language')||'system';
 const now=Date.now();
 const snapshot={settings,usage:{five_hour:2,weekly:18,five_reset:new Date(now+3600000).toISOString(),weekly_reset:new Date(now+86400000).toISOString(),primary_confirmed:true,plan:'Plus',allowed:true,limit_reached:false,checked_at:new Date(now).toISOString()},credits:null,global:null,armed:false,ntfy_status:'',next:null,error:null,signed_in:true};
 const disabled=()=>({enabled:false,paired:false,endpoint:null,role:'disabled',leader:null,updated_at:null,error:null,version:'9.8.7'});
 window.mockStatus=disabled();
 const iso=t=>new Date(t).toISOString();
 const sample=(when,five)=>({at:iso(when),five_hour:five,weekly:18,five_reset:snapshot.usage.five_reset,weekly_reset:snapshot.usage.weekly_reset});
 const history=[sample(now-20*60_000,1),sample(now-10*60_000,2)];
 const peerSample=sample(now-5*60_000,3);
 window.mockMerged=false;
 window.mockQuotaFail=false;
 window.mockGlobalFixture=()=>{
  snapshot.global={last_reset_at:iso(now-3600000),avg_days:3,median_days:2,
   announcement_post_at:iso(now-3500000),announced_deadline_at:iso(now+1800000),forecast_checked_at:iso(now),verified_reset_times:[iso(now-45*86400000),iso(now-3600000)]};
 };
 window.mockSlowRefresh=false;
 window.mockIdle=()=>{
   snapshot.usage.primary_confirmed=false;snapshot.usage.five_hour=0;snapshot.usage.checked_at=iso(Date.now());snapshot.usage.allowed=true;
   snapshot.next={at:Math.floor((now+1800000)/1000),kind:"anchor",reason:"5h 重置後接續",auto_count:1};
 };
 window.mockStarted=()=>{snapshot.usage.primary_confirmed=true;snapshot.usage.five_hour=2;snapshot.usage.five_reset=iso(Date.now()+5*3600000);snapshot.usage.checked_at=iso(Date.now());};

 window.mockBankedId=null;
 window.mockArmId=null;
 window.mockBankedFixture=()=>{
   snapshot.usage.weekly=30;
   snapshot.credits={count:2,available:[
    {id:'z',title:'Mock credit',description:'Fixture only',expires_at:new Date(now+86400000).toISOString()},
    {id:'a',title:'Mock credit',description:'Fixture only',expires_at:new Date(now+86400000).toISOString()}
   ]};
 };
 window.mockBankedExhausted=()=>{snapshot.usage.five_hour=100;snapshot.usage.checked_at=iso(Date.now());};
 window.mockRemoveFirstCredit=()=>{snapshot.credits.available=snapshot.credits.available.filter(x=>x.id!=='a');snapshot.credits.count=1;};
 window.mockPairCount=0;
 window.mockIncludedHistory=null;
 window.mockCodeValid=false;
 window.mockPairFail=false;
 window.mockCalls=[];
 window.__TAURI_INTERNALS__={
  transformCallback:()=>1,unregisterCallback:()=>{},
  invoke:async(cmd,args)=>{
   mockCalls.push(cmd);
   if(cmd==='plugin:app|version')return '9.9.9';
   if(cmd==='get_local_state')return {snapshot,history,events:window.localeFixture?[{at:iso(now-60_000),kind:'scheduler',detail:'接續請求已完成，稍後只查詢用量以確認新 5h 視窗 (Android)'}]:[]};
   if(cmd==='get_snapshot')return snapshot;
   if(cmd==='manual_trigger'){mockStarted();return 'started';}
   if(cmd==='set_ui_language'){settings.language=args.language;localStorage.setItem('test-language',args.language);return snapshot;}
   if(cmd==='refresh'){
    if(mockSlowRefresh)await new Promise(r=>setTimeout(r,1200));
    if(mockStatus.paired&&!mockMerged){history.push(peerSample);mockMerged=true;}
    if(mockQuotaFail)throw new Error("mock official quota error");
    return snapshot;
   }
   if(cmd==='sync_status'||cmd==='sync_now')return mockStatus;
   if(cmd==='sync_configure'){
    mockPairCount++;mockIncludedHistory=args.includeHistory;
    mockCodeValid=/^[0-9a-f]{64}$/.test(args.code)&&args.endpoint==='https://sync.example.test/';
    if(mockPairFail)throw new Error('transport leaked mock code: '+args.code);
    mockStatus={enabled:true,paired:true,endpoint:args.endpoint,role:android?'follower':'leader',leader:'desktop',updated_at:Math.floor(Date.now()/1000),leader_expires_at:Math.floor(Date.now()/1000)+120,history_complete:true,has_more:false,backlog:0,uploaded:2,downloaded:1,error:null,version:'9.8.7'};
    return mockStatus;
   }
   if(cmd==='sync_disable'){mockStatus=disabled();return mockStatus;}
   if(cmd==='banked_reset'){
    mockBankedId=args.creditId;
    if(!snapshot.credits.available.some(x=>x.id===args.creditId))throw new Error('Mock selected target no longer available');
    return snapshot;
   }
   if(cmd==='toggle_banked_armed'){mockArmId=args.creditId;snapshot.armed=!snapshot.armed;return snapshot;}
   if(cmd==='android_platform_status')return {exact_alarm:false,exact_alarm_supported:true,battery_exempt:false,background_restricted:false,power_save:false,last_alarm_received:'',last_backup_received:'',last_sampling_ms:0,next_alarm_ms:0,sampling_job_pending:false,backup_job_pending:false};
   if(cmd.includes('is_permission_granted'))return true;
   if(cmd.includes('listen'))return 1;
   return null;
  }
 };
})();
"""
