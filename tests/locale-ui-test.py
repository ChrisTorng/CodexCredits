"""Browser checks for live bilingual UI and persisted device-local choice."""
from functools import partial
from http.server import SimpleHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from threading import Thread
import os,re
from playwright.sync_api import sync_playwright,expect
from sync_fixture import MOCK
app=Path("dist").resolve()
server=ThreadingHTTPServer(("127.0.0.1",0),partial(SimpleHTTPRequestHandler,directory=str(app)))
Thread(target=server.serve_forever,daemon=True).start()
url=f"http://127.0.0.1:{server.server_port}/"
try:
 with sync_playwright() as pw:
  browser=pw.chromium.launch(**({"executable_path":os.environ["TEST_CHROMIUM_PATH"]} if os.environ.get("TEST_CHROMIUM_PATH") else {}))
  for system,android in [("en-US",True),("zh-TW",True),("en-US",False),("zh-TW",False)]:
   page=browser.new_page(locale=system,viewport={"width":360 if android else 1100,"height":780},user_agent="Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/134 Mobile Safari/537.36" if android else None,has_touch=android)
   errors=[];page.on("pageerror",lambda e:errors.append(str(e)))
   page.add_init_script("window.localeFixture=true;"+MOCK)
   page.goto(url)
   expect(page.locator("#primary-percent")).to_contain_text("98%")
   assert page.locator("html").get_attribute("lang")==("en" if system=="en-US" else "zh-TW")
   settings='[data-tab="settings"]' if android else '[data-group="planning"]'
   status='[data-tab="status"]' if android else '[data-group="usage"]'
   page.locator(settings).click()
   expect(page.locator("#language")).to_have_value("system")
   page.locator("#language").select_option("en")
   expect(page.locator("html")).to_have_attribute("lang","en")
   expect(page.locator("label[for=language]")).to_have_text("Language")
   expect(page.locator("#settings-account")).to_contain_text("Signed in")
   if android:
    expect(page.locator("#android-policy-status")).to_contain_text("Exact alarms")
    page.locator('[data-tab="schedule"]').click()
   expect(page.locator("#weekly-edit")).to_have_text("Edit")
   page.locator("#weekly-edit").click()
   expect(page.locator("#rule-title")).to_have_text("Weekly default")
   expect(page.locator("#rule-add")).to_have_text("+ Add start rule")
   page.locator("#rule-cancel").click()
   page.locator(status).click()
   expect(page.locator("#check")).to_have_text("Refresh status")
   expect(page.locator("#weekly-percent")).to_have_text("82% left")
   expect(page.locator("#trigger")).not_to_be_visible()
   page.evaluate("mockIdle()")
   page.locator("#check").click()
   expect(page.locator(".primary-plot #trigger")).to_be_visible()
   expect(page.locator("#trigger")).to_have_text("Start 5h")
   expect(page.locator("#status-next")).to_be_visible()
   # Explicit cancel does not call the native trigger.
   page.once("dialog",lambda d:d.dismiss())
   page.locator("#trigger").click()
   assert page.evaluate("!mockCalls.includes('manual_trigger')")
   page.once("dialog",lambda d:d.accept())
   page.locator("#trigger").click()
   expect(page.locator("#trigger")).not_to_be_visible()
   expect(page.locator("#status-next")).to_be_visible()
   page.evaluate("mockGlobalFixture()")
   page.locator("#check").click()
   expect(page.locator("#weekly-title")).to_have_text("Global Reset")
   expect(page.locator("#global-reset-source")).to_contain_text("By")
   page.locator("#calendar-toggle").click()
   expect(page.locator(".calendar-weekday").first).to_have_text("Sun")
   page.locator("#calendar-toggle").click()
   if android: page.locator('[data-tab="history"]').click()
   expect(page.locator("#event-list")).to_contain_text("Continuation request completed")
   # Explicit Chinese switches back without a reload or changing app data.
   page.locator(settings).click()
   page.locator("#language").select_option("zh-TW")
   expect(page.locator("html")).to_have_attribute("lang","zh-TW")
   expect(page.locator("label[for=language]")).to_have_text("語言")
   expect(page.locator("#settings-account")).to_contain_text("已登入")
   page.locator(status).click()
   expect(page.locator("#weekly-title")).to_have_text("全域重置")
   expect(page.locator("#reset-title")).to_contain_text("預存重置")
   page.evaluate("mockIdle()");page.locator("#check").click()
   expect(page.locator("#trigger")).to_have_text("開始 5 小時")
   expect(page.locator("#trigger")).to_be_visible()
   page.reload()
   expect(page.locator("html")).to_have_attribute("lang","zh-TW")
   page.locator(settings).click()
   expect(page.locator("#language")).to_have_value("zh-TW")
   page.locator("#language").select_option("system")
   expect(page.locator("html")).to_have_attribute("lang","en" if system=="en-US" else "zh-TW")
   assert not errors,errors
   assert page.evaluate("document.documentElement.scrollWidth<=innerWidth+1")
   page.close()
  browser.close()
finally:server.shutdown()
print("Bilingual Android/Windows browser: system language, instant switching, persistence, calendar, history, rules passed")
