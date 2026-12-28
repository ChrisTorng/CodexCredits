"""Offline browser regression: Android-sized UI and mocked Tauri IPC.
No real login credentials, network authentication or quota reset is used."""
from functools import partial
import os
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from playwright.sync_api import sync_playwright, expect

app = Path("dist").resolve()
assert (app/"index.html").is_file()
server = ThreadingHTTPServer(("127.0.0.1", 0), partial(SimpleHTTPRequestHandler, directory=str(app)))
Thread(target=server.serve_forever, daemon=True).start()
url = f"http://127.0.0.1:{server.server_port}/"
mock = r"""
(() => {
 const settings={mode:'off',missed_anchor_policy:'next_slot',sampling_minutes:10,retention_days:30,rules:[],overrides:{},ntfy_topic:'',theme:'system',native_notify_enabled:false};
 let signed=false;
 let usage=null;
 let global=null;
 const now=Date.now(),isot=n=>new Date(n).toISOString();
 const history=[{at:isot(now-1200000),five_hour:1,weekly:18,five_reset:isot(now+3600000),weekly_reset:isot(now+86400000)},
 {at:isot(now-600000),five_hour:2,weekly:18,five_reset:isot(now+3600000),weekly_reset:isot(now+86400000)}];
 for(let d=1;d<=9;d++){
   const noon=new Date();noon.setDate(noon.getDate()-d);noon.setHours(12,0,0,0);
   for(let i=0;i<4;i++)history.push({at:isot(+noon+i*600000),five_hour:i,weekly:18,five_reset:isot(+noon+5*3600000),weekly_reset:isot(+noon+86400000)});
 }
 window.mockGlobal=(hours)=>{global=hours===null?null:{last_reset_at:isot(now-2*86400000),avg_days:3,median_days:2,announcement_post_at:isot(now-3600000),announced_deadline_at:isot(now+hours*3600000)};};
 const snapshot=()=>({settings,usage,credits:signed?{count:1,available:[{id:'test',title:'Test',description:'Mock only',expires_at:isot(now+86400000)}]}:null,
 global,armed:false,ntfy_status:'',next:null,error:null,signed_in:signed});
 window.mockCalls=[];
 window.__TAURI_INTERNALS__={
   transformCallback:()=>1,unregisterCallback:()=>{},invoke:async(cmd,args)=>{
    window.mockCalls.push(cmd);
    if(cmd==='get_local_state')return {snapshot:snapshot(),history:signed?history:[],events:[]};
    if(cmd==='get_snapshot')return snapshot();
    if(cmd==='login_with_chatgpt')return new Promise((resolve,reject)=>{
      window.mockCancel=()=>reject('使用者取消授權');
      window.mockLogin=()=>{signed=true;usage={five_hour:2,weekly:18,five_reset:isot(now+3600000),weekly_reset:isot(now+86400000),primary_confirmed:true,plan:'Plus',allowed:true,limit_reached:false,checked_at:isot(now)};resolve(snapshot());};
    });
    if(cmd==='refresh')return snapshot();
    if(cmd==='sign_out'){signed=false;usage=null;return snapshot();}
    if(cmd==='android_platform_status')return {exact_alarm:false,exact_alarm_supported:true,battery_exempt:false,background_restricted:true,power_save:false,last_alarm_received:'',last_backup_received:'',last_sampling_ms:0,next_alarm_ms:0,sampling_job_pending:false,backup_job_pending:false};
    if(cmd==='android_open_system_settings')return null;
    if(cmd.includes('is_permission_granted'))return true;
    if(cmd.includes('listen'))return 1;
    return null;
   }
 };
})();
"""
try:
    with sync_playwright() as pw:
        browser=pw.chromium.launch(**({"executable_path": os.environ["TEST_CHROMIUM_PATH"]} if os.environ.get("TEST_CHROMIUM_PATH") else {}))
        page=browser.new_page(locale="zh-TW",viewport={"width":360,"height":780},user_agent="Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/134 Mobile Safari/537.36",has_touch=True)
        errors=[]
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.add_init_script(mock)
        page.goto(url)
        expect(page.locator("#page-settings")).to_be_visible()
        expect(page.locator("#login")).to_have_text("等待登入…")
        expect(page.locator("#settings-account")).to_contain_text("系統瀏覽器")
        expect(page.locator("#android-policy-status")).to_contain_text("精準鬧鐘：未允許")
        assert "三星" not in page.locator("#page-settings").inner_text()
        assert page.evaluate("mockCalls.filter(x=>x==='login_with_chatgpt').length")==1
        page.evaluate("mockCancel()")
        expect(page.locator("#login")).to_have_text("重新登入")
        expect(page.locator("#settings-account")).to_contain_text("登入未完成")
        page.reload()
        expect(page.locator("#page-settings")).to_be_visible()
        expect(page.locator("#login")).to_have_text("登入 ChatGPT")
        assert page.evaluate("mockCalls.filter(x=>x==='login_with_chatgpt').length")==0
        page.locator("#login").click()
        expect(page.locator("#login")).to_have_text("等待登入…")
        page.evaluate("mockLogin()")
        expect(page.locator("#page-status")).to_be_visible()
        expect(page.locator("#reset-action")).to_be_visible()
        expect(page.locator("#primary-chart canvas").first).to_be_visible()
        # Real CDP touch gestures: plots scrub their time axis, while a
        # gesture on non-chart content reveals the actual adjacent page.
        swipe_session=page.context.new_cdp_session(page)
        def touch(kind, x=0, y=0):
            swipe_session.send("Input.dispatchTouchEvent", {"type":kind,"touchPoints":[] if kind in ("touchEnd","touchCancel") else [{"x":x,"y":y}]})
        def move(x,y):
            touch("touchMove",x,y)
            page.wait_for_timeout(25)
        plot=page.locator("#primary-chart").bounding_box()
        y=int(plot["y"]+plot["height"]*.45)
        x=int(plot["x"]+plot["width"]*.8)
        touch("touchStart",x,y)
        move(x-35,y)
        readout=page.locator("#primary-chart-readout").inner_text()
        move(x-95,y)
        assert page.locator("#primary-chart-readout").inner_text()!=readout
        touch("touchEnd")
        expect(page.locator("#page-status")).to_be_visible()
        assert not page.locator(".swipe-preview").count()
        # Drag from header (outside charts and controls), verify partial
        # movement before release and a real, painted history neighbour.
        header=page.locator(".app-header").bounding_box()
        assert header["height"]<=32
        y=int(header["y"]+header["height"]/2)
        touch("touchStart",300,y)
        move(250,y);move(195,y)
        assert page.locator("#page-status").bounding_box()["x"] < -80
        expect(page.locator("#page-history")).to_have_class("page history-page swipe-preview")
        assert page.locator("#page-history").bounding_box()["x"] < 300
        assert page.locator("#page-history canvas").count()>0
        expect(page.locator('[data-tab="status"]')).to_have_attribute("aria-selected","true")
        touch("touchEnd")
        expect(page.locator('[data-tab="history"]')).to_have_attribute("aria-selected","true")
        assert page.locator("#page-history").bounding_box()["x"]==0
        # Short drag cancels smoothly instead of changing tabs.
        touch("touchStart",90,y);move(112,y)
        page.wait_for_timeout(180)
        touch("touchEnd")
        page.wait_for_timeout(260)
        expect(page.locator('[data-tab="history"]')).to_have_attribute("aria-selected","true")
        assert page.locator("#page-history").bounding_box()["x"]==0
        assert not page.locator(".swipe-preview").count()
        # Return, then verify boundary rubber-banding and cancellation.
        touch("touchStart",60,y);move(115,y);move(180,y);touch("touchEnd")
        expect(page.locator('[data-tab="status"]')).to_have_attribute("aria-selected","true")
        touch("touchStart",60,y);move(200,y);touch("touchEnd")
        page.wait_for_timeout(260)
        assert page.locator("#page-status").bounding_box()["x"]==0
        assert not page.locator(".swipe-preview").count()
        # The same interaction works on content outside the plot and across
        # all four tabs; the mobile chart itself never navigates.
        for selector, target in [(".quota .card-title","history"),(".history-events h2","schedule"),("#page-schedule h3","settings")]:
            surface=page.locator(selector).first.bounding_box()
            sy=int(surface["y"]+surface["height"]/2)
            touch("touchStart",290,sy);move(235,sy);move(165,sy);touch("touchEnd")
            expect(page.locator(f'[data-tab="{target}"]')).to_have_attribute("aria-selected","true")
        page.locator('[data-tab="status"]').click()
        for width in [320,360,390,1024]:
            page.set_viewport_size({"width":width,"height":780})
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1")
            assert page.locator(".app-header").bounding_box()["height"]<=32
            assert page.locator(".tabs").bounding_box()["height"]<=48
        page.set_viewport_size({"width":360,"height":780})
        if os.environ.get("UI_SCREENSHOT"):
            page.screenshot(path=os.environ["UI_SCREENSHOT"])
        # Announcement before weekly reset replaces the weekly horizon, and
        # the entire calendar header is visibly clickable on narrow phones.
        page.evaluate("mockGlobal(5)")
        page.locator("#check").click()
        expect(page.locator("#weekly-title")).to_have_text("全域重置")
        expect(page.locator(".weekly-quota")).to_have_class("card quota weekly-quota global-target")
        expect(page.locator("#weekly-chart-readout")).to_contain_text("期限目標剩")
        expect(page.locator("#weekly-deviation")).to_have_text("")
        expect(page.locator("#global-countdown")).to_contain_text("剩")
        expect(page.locator("#global-reset-source")).to_contain_text("公告")
        assert page.locator("#calendar-toggle").bounding_box()["width"]>270
        page.locator("#calendar-toggle").click()
        expect(page.locator("#reset-calendar")).to_be_visible()
        expect(page.locator("#calendar-toggle")).to_have_attribute("aria-expanded","true")
        page.locator("#calendar-toggle").click()
        expect(page.locator("#reset-calendar")).not_to_be_visible()
        for width in [320,360,390,1024]:
            page.set_viewport_size({"width":width,"height":780})
            assert page.locator(".global-reset-meta").evaluate("e=>e.scrollWidth<=e.clientWidth+1")
            assert page.locator("#calendar-toggle").evaluate("e=>e.scrollWidth<=e.clientWidth+1")
        page.set_viewport_size({"width":360,"height":780})
        page.evaluate("mockGlobal(30)")
        page.locator("#check").click()
        expect(page.locator("#weekly-title")).to_have_text("週用量")
        expect(page.locator("#global-countdown")).to_contain_text("剩")
        page.evaluate("mockGlobal(-0.1)")
        page.locator("#check").click()
        expect(page.locator("#weekly-title")).to_have_text("週用量")
        expect(page.locator("#global-countdown")).to_contain_text("逾時")
        expect(page.locator("#global-countdown")).to_contain_text("待確認")
        page.locator("#calendar-toggle").click()
        expect(page.locator(".calendar-day.overdue-reset")).to_have_count(1)
        page.locator("#calendar-toggle").click()
        page.evaluate("mockGlobal(null)")
        page.locator("#check").click()
        expect(page.locator("#global-countdown")).not_to_be_visible()

        page.locator("#reset-action").click()
        expect(page.locator("#reset-dialog")).to_be_visible()
        assert page.evaluate("window.codexCreditsBack()") is True
        expect(page.locator("#reset-dialog")).not_to_be_visible()
        expect(page.locator("#page-status")).to_be_visible()
        assert not page.evaluate("mockCalls.includes('banked_reset') || mockCalls.includes('toggle_banked_armed')")
        # User goes upward from today/yesterday to older days; do not allocate
        # a canvas for every retained date. Verify real mobile touch scrolling.
        page.locator('[data-tab="history"]').click()
        expect(page.locator("#history-scroll")).to_be_visible()
        expect(page.locator(".history-chart")).to_have_count(10)
        page.wait_for_function("""() => {
          const h=document.getElementById('history-scroll');
          return h.scrollHeight-h.clientHeight-h.scrollTop<5 && document.querySelector('.history-chart:last-child canvas');
        }""")
        assert 2<=page.locator(".history-chart canvas").count()<=5
        assert page.locator(".history-chart").first.locator("canvas").count()==0
        expect(page.locator("#history-rail")).to_be_visible()
        bottom_thumb=page.locator("#history-thumb").bounding_box()["y"]
        rail=page.locator("#history-rail").bounding_box()
        assert bottom_thumb>rail["y"]+rail["height"]*.5
        pos=page.locator("#history-scroll").bounding_box()
        old=page.locator("#history-scroll").evaluate("e=>e.scrollTop")
        session=page.context.new_cdp_session(page)
        x=int(pos["x"]+pos["width"]*.5)
        y=int(pos["y"]+pos["height"]*.25)
        session.send("Input.dispatchTouchEvent",{"type":"touchStart","touchPoints":[{"x":x,"y":y}]})
        for i in range(1,9):
            session.send("Input.dispatchTouchEvent",{"type":"touchMove","touchPoints":[{"x":x,"y":y+i*10}]})
            page.wait_for_timeout(20)
        session.send("Input.dispatchTouchEvent",{"type":"touchEnd","touchPoints":[]})
        page.wait_for_function("(old)=>document.getElementById('history-scroll').scrollTop<old-15",arg=old)
        page.locator("#history-scroll").evaluate("e=>e.scrollTop=0")
        expect(page.locator(".history-chart").first.locator("canvas").first).to_be_visible()
        expect(page.locator("#history-rail")).to_be_visible()
        assert page.locator("#history-thumb").bounding_box()["y"]<bottom_thumb-10
        page.wait_for_function("()=>!document.querySelector('.history-chart:last-child canvas')")
        assert page.locator(".history-chart canvas").count()<=5
        page.evaluate("window.dispatchEvent(new Event('focus'))")
        page.wait_for_timeout(200)
        assert page.locator("#history-scroll").evaluate("e=>e.scrollTop")<5
        page.locator("#history-scroll").evaluate("e=>e.scrollTop=e.scrollHeight")
        expect(page.locator(".history-chart").last.locator("canvas").first).to_be_visible()
        assert page.locator(".history-chart canvas").count()<=5

        page.locator('[data-tab="schedule"]').click()
        page.locator("#weekly-edit").click()
        expect(page.locator("#rule-dialog")).to_be_visible()
        assert page.evaluate("window.codexCreditsBack()") is True
        expect(page.locator("#rule-dialog")).not_to_be_visible()
        assert page.evaluate("window.codexCreditsBack()") is True
        expect(page.locator("#page-status")).to_be_visible()
        assert page.evaluate("window.codexCreditsBack()") is False
        page.locator('[data-tab="settings"]').click()
        expect(page.locator("#settings-account")).to_contain_text("已登入")
        page.once("dialog", lambda d: d.accept())
        page.locator("#logout").click()
        expect(page.locator("#login")).to_have_text("登入 ChatGPT")
        assert page.evaluate("mockCalls.filter(x=>x==='login_with_chatgpt').length")==1
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1")
        assert not errors,errors
        browser.close()
finally:
    server.shutdown()
print("Android-sized browser: login, Back, chart scrubbing, finger-tracked tab paging, cancellation, all tabs, and compact layout passed")
