"""Offline desktop/mobile browser tests of the shared cross-device Settings UI.
Run after building the frontend: python tests/sync-ui-test.py.
No real cloud requests, credentials, or quota actions are performed.
"""
from functools import partial
import os
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread

from playwright.sync_api import sync_playwright, expect

app = Path("dist").resolve()
assert (app / "index.html").is_file(), "Build frontend before running this test"
server = ThreadingHTTPServer(
    ("127.0.0.1", 0), partial(SimpleHTTPRequestHandler, directory=str(app))
)
Thread(target=server.serve_forever, daemon=True).start()
url = f"http://127.0.0.1:{server.server_port}/"

MOCK = r"""
(() => {
 const android=/Android/.test(navigator.userAgent);
 const platform=android?'android':'desktop';
 const settings={mode:'off',missed_anchor_policy:'next_slot',sampling_minutes:10,retention_days:30,rules:[],overrides:{},ntfy_topic:'',theme:'system',native_notify_enabled:false};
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

 window.mockBankedId=null;
 window.mockArmId=null;
 window.mockBankedFixture=()=>{
   snapshot.usage.weekly=30;
   snapshot.credits={count:2,available:[
    {id:'z',title:'Mock credit',description:'Fixture only',expires_at:new Date(now+86400000).toISOString()},
    {id:'a',title:'Mock credit',description:'Fixture only',expires_at:new Date(now+86400000).toISOString()}
   ]};
 };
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
   if(cmd==='get_local_state')return {snapshot,history,events:[]};
   if(cmd==='get_snapshot')return snapshot;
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
try:
    with sync_playwright() as pw:
        browser = pw.chromium.launch(**({"executable_path": os.environ["TEST_CHROMIUM_PATH"]} if os.environ.get("TEST_CHROMIUM_PATH") else {}))
        for android in (False, True):
            kwargs = {"viewport": {"width": 360 if android else 1280, "height": 800}}
            if android:
                kwargs.update(user_agent="Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/134 Mobile Safari/537.36",has_touch=True)
            page = browser.new_page(**kwargs)
            errors = []
            page.on("pageerror", lambda e: errors.append(str(e)))
            page.on("dialog", lambda dialog: dialog.accept())
            page.add_init_script(MOCK)
            page.goto(url)
            page.locator('[data-tab="settings"]' if android else '[data-group="planning"]').click()
            expect(page.locator("#page-settings")).to_be_visible()
            expect(page.locator("#app-version")).to_have_text("v9.9.9")
            expect(page.locator("#sync-status")).to_contain_text("未啟用")
            expect(page.locator("#sync-history")).not_to_be_checked()
            expect(page.locator("#sync-code")).to_have_attribute("type","password")
            expect(page.locator("#sync-pair")).to_be_enabled()
            expect(page.locator("#sync-disable")).not_to_be_visible()
            page.locator("#sync-endpoint").fill("http://sync.example.test")
            page.locator("#sync-code").fill("a"*64)
            page.locator("#sync-pair").click()
            expect(page.locator("#sync-feedback")).to_contain_text("HTTPS")
            assert page.evaluate("mockPairCount")==0
            page.locator("#sync-endpoint").fill("https://sync.example.test")
            page.locator("#sync-code").fill("invalid")
            page.locator("#sync-pair").click()
            expect(page.locator("#sync-feedback")).to_contain_text("64")
            assert page.evaluate("mockPairCount")==0
            # An IPC failure must not render the pairing secret and the input clears.
            page.evaluate("mockPairFail=true")
            page.locator("#sync-code").fill("a"*64)
            page.locator("#sync-pair").click()
            expect(page.locator("#sync-feedback")).to_contain_text("配對失敗")
            expect(page.locator("#sync-code")).to_have_value("")
            assert "a"*64 not in page.locator("#page-settings").inner_text()
            assert page.evaluate("JSON.stringify(localStorage)").find("a"*64)<0
            page.evaluate("mockPairFail=false")
            page.locator("#sync-code").fill("A"*64)
            page.locator("#sync-pair").click()
            expect(page.locator("#sync-status")).to_contain_text("主控：電腦")
            expect(page.locator("#sync-status")).to_contain_text("同步完成")
            expect(page.locator("#sync-status")).to_contain_text("電腦")
            assert "最近同步" not in page.locator("#sync-status").inner_text()
            expect(page.locator("#sync-code")).to_have_value("")
            expect(page.locator("#sync-details")).not_to_be_visible()
            expect(page.locator("#sync-toggle")).to_have_attribute("aria-expanded","false")
            expect(page.locator("#sync-pair")).not_to_be_visible()
            page.locator("#sync-toggle").click()
            expect(page.locator("#sync-details")).to_be_visible()
            expect(page.locator("#sync-disable")).to_be_enabled()
            expect(page.locator("#sync-code")).not_to_be_visible()
            assert page.evaluate("mockCodeValid && mockIncludedHistory===false")
            # Simulate PC disconnect/mobile failover and loss of cloud coordination.
            if android:
                page.evaluate("Object.assign(mockStatus,{role:'leader',leader:'android'})")
                page.locator("#sync-recheck").click()
                expect(page.locator("#sync-status")).to_contain_text("主控：手機")
            page.evaluate("Object.assign(mockStatus,{leader_expires_at:Math.floor(Date.now()/1000)-1})")
            page.locator("#sync-recheck").click()
            expect(page.locator("#sync-status")).to_contain_text("主控待確認")
            assert "同步完成" not in page.locator("#sync-status").inner_text()
            page.evaluate("Object.assign(mockStatus,{leader_expires_at:Math.floor(Date.now()/1000)+120,has_more:true,backlog:24,history_complete:false})")
            page.locator("#sync-recheck").click()
            expect(page.locator("#sync-status")).to_contain_text("待傳 24 筆")
            page.evaluate("Object.assign(mockStatus,{role:'offline',leader:null,error:'mock private transport error'})")
            page.locator("#sync-recheck").click()
            expect(page.locator("#sync-status")).to_contain_text("本機排程仍有效")
            assert "mock private transport error" not in page.locator("#page-settings").inner_text()
            page.locator("#sync-disable").click()
            expect(page.locator("#sync-status")).to_contain_text("未啟用")
            page.locator("#sync-history").check()
            page.locator("#sync-code").fill("b"*64)
            page.locator("#sync-pair").click()
            expect(page.locator("#sync-details")).not_to_be_visible()
            assert page.evaluate("mockIncludedHistory===true")
            expect(page.locator("#sync-history")).not_to_be_checked()
            assert not page.evaluate("mockCalls.includes('save_settings') || mockCalls.includes('manual_trigger') || mockCalls.includes('banked_reset')")
            assert page.locator(".sync-card").evaluate("e=>e.scrollWidth<=e.clientWidth+1")
            # Banked Reset must forward the exact ID shown in the dialog despite
            # equal expiry dates or a fresher quota list losing that credit.
            if android:
                page.locator('[data-tab="schedule"]').click()
                expect(page.locator("#mode")).to_be_disabled()
                expect(page.locator("#sync-plan-note")).to_contain_text("主要裝置")
                page.locator('[data-tab="settings"]').click()
            page.evaluate("mockGlobalFixture();Object.assign(mockStatus,{role:'leader',leader:"+("'android'" if android else "'desktop'")+"});mockBankedFixture()")
            if page.locator("#sync-toggle").get_attribute("aria-expanded")=="false":
                page.locator("#sync-toggle").click()
            page.locator("#sync-recheck").click()
            expect(page.locator("#sync-status")).to_contain_text("主控："+("手機" if android else "電腦"))
            page.locator('[data-tab="status"]' if android else '[data-group="usage"]').click()
            expect(page.locator("#home-sync-status")).to_contain_text("主控："+("手機" if android else "電腦"))
            # The homepage refresh button runs one official+relay refresh, reload the union
            # and confirm the coordinator state. No second network exchange.
            expect(page.locator("#top-refresh")).to_have_count(0)
            expect(page.locator("#check")).to_have_text("更新狀態")
            expect(page.locator("#global-reset-source")).to_contain_text("公告最遲")
            assert page.locator("#weekly-chart").evaluate("e=>e.clientHeight") > page.locator("#primary-chart").evaluate("e=>e.clientHeight") + 110
            assert page.locator(".weekly-quota").evaluate("e=>e.clientHeight") > page.locator(".quota").first.evaluate("e=>e.clientHeight") + 80
            assert page.locator(".weekly-quota .card-title").evaluate("e=>e.scrollWidth<=e.clientWidth+1")
            assert page.locator(".weekly-quota .card-title>strong").evaluate("e=>e.getBoundingClientRect().height<25")
            expect(page.locator("#reset-calendar")).to_be_hidden()
            expect(page.locator("#calendar-toggle")).to_have_attribute("aria-expanded","false")
            page.locator("#calendar-toggle").click()
            expect(page.locator("#reset-calendar")).to_be_visible()
            expect(page.locator("#calendar-grid .calendar-day")).to_have_count(35)
            expect(page.locator("#calendar-grid .announced-reset")).to_have_count(1)
            expect(page.locator("#calendar-grid .observed-reset")).to_have_count(1)
            page.locator("#calendar-grid .announced-reset").click()
            expect(page.locator("#calendar-detail")).to_contain_text("公告最遲")
            page.locator("#calendar-toggle").click()
            expect(page.locator("#reset-calendar")).to_be_hidden()
            expect(page.locator("#global-reset-source")).to_contain_text("公告最遲")
            page.locator("#check").scroll_into_view_if_needed()
            page.evaluate("mockSlowRefresh=true")
            before=page.evaluate("mockCalls.length")
            page.locator("#check").click()
            expect(page.locator("#home-sync-status")).to_contain_text("更新中")
            expect(page.locator("#account")).not_to_be_visible()
            page.wait_for_function("(before)=>mockCalls.slice(before).includes('refresh') && mockCalls.slice(before).includes('get_local_state')",arg=before)
            expect(page.locator("#check")).to_be_enabled()
            assert page.evaluate("mockMerged") is True
            assert page.evaluate("(before)=>mockCalls.slice(before).filter(x=>x==='refresh').length",arg=before)==1
            assert not page.evaluate("(before)=>mockCalls.slice(before).includes('sync_now')",arg=before)
            page.evaluate("mockQuotaFail=true")
            before=page.evaluate("mockCalls.length")
            page.locator("#check").click()
            expect(page.locator("#check")).to_be_enabled()
            assert page.evaluate("(before)=>mockCalls.slice(before).includes('get_local_state') && mockCalls.slice(before).includes('sync_status')",arg=before)
            page.evaluate("mockQuotaFail=false")
            expect(page.locator("#reset-action")).to_be_visible()
            chart=page.locator("#primary-chart canvas").first
            box=chart.bounding_box()
            # Select a real sample near the right side of the active 5h window.
            if android:
                chart.tap(position={"x":int(box["width"]*.78),"y":int(box["height"]*.4)})
            else:
                chart.hover(position={"x":int(box["width"]*.78),"y":int(box["height"]*.4)})
            expect(page.locator("#primary-chart-readout")).to_contain_text("實際")
            readout=page.locator("#primary-chart-readout").bounding_box()
            assert readout["y"]>=box["y"]+box["height"]-1
            # A real tooltip must not obscure the plotted canvas.
            assert page.locator("#primary-chart [class*='tooltip']:visible").count()==0
            page.locator("#reset-action").click()
            page.locator("#reset-arm").click()
            expect(page.locator("#reset-dialog")).not_to_be_visible()
            assert page.evaluate("mockArmId")== "a"
            page.locator("#reset-action").click()
            page.evaluate("mockRemoveFirstCredit()")
            page.locator("#reset-now").click()
            expect(page.locator("#toast-message")).to_contain_text("Banked Reset 未完成")
            assert page.evaluate("mockBankedId")== "a"
            assert not errors, errors
            page.close()
        browser.close()
finally:
    server.shutdown()
print("Cross-device Settings: desktop and mobile mock regression passed")
