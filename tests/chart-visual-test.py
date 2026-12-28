"""Check actual Canvas stroke colors and meaningful reset accents in both themes."""
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
import os
from playwright.sync_api import sync_playwright, expect
from sync_fixture import MOCK
server=ThreadingHTTPServer(("127.0.0.1",0),partial(SimpleHTTPRequestHandler,directory=str(Path("dist").resolve())))
Thread(target=server.serve_forever,daemon=True).start()
try:
 with sync_playwright() as pw:
  browser=pw.chromium.launch(**({"executable_path":os.environ["TEST_CHROMIUM_PATH"]} if os.environ.get("TEST_CHROMIUM_PATH") else {}))
  for scheme,grid in [("dark","#3d424b"),("light","#e2e5ea")]:
   for lang in ["zh-TW","en-US"]:
    page=browser.new_page(locale=lang,color_scheme=scheme,viewport={"width":360,"height":780},user_agent="Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/134 Mobile Safari/537.36",has_touch=True)
    page.add_init_script(MOCK+"""
    window.chartStrokes=[];
    const original=CanvasRenderingContext2D.prototype.stroke;
    CanvasRenderingContext2D.prototype.stroke=function(...args){
      if(this.canvas.closest('#primary-chart'))chartStrokes.push(['five',this.strokeStyle]);
      if(this.canvas.closest('#weekly-chart'))chartStrokes.push(['week',this.strokeStyle]);
      return original.apply(this,args);
    };
    """)
    page.goto(f"http://127.0.0.1:{server.server_port}/")
    expect(page.locator("#primary-percent")).to_contain_text("98%")
    page.wait_for_function("([g])=>['five','week'].every(kind=>chartStrokes.some(([k,c])=>k===kind&&c===g))",arg=[grid])
    # The five-hour grid cannot fall back to black and the weekly daily
    # dividers cannot inherit the orange series color.
    assert page.evaluate("!chartStrokes.some(([k,c])=>c==='#000000')")
    bank=page.locator("#banked-card")
    expect(bank).to_have_class("card banked banked-empty")
    assert bank.evaluate("e=>getComputedStyle(e).backgroundColor===getComputedStyle(e.parentElement.querySelector('.card.quota')).backgroundColor")
    if scheme=="dark" and lang=="zh-TW" and os.environ.get("TEST_SCREENSHOT_DIR"):
     page.screenshot(path=str(Path(os.environ["TEST_SCREENSHOT_DIR"])/"cc48-empty.png"))
    page.locator("#calendar-toggle").scroll_into_view_if_needed()
    arrow=page.locator(".calendar-chevron")
    x=arrow.bounding_box()["x"]
    before=arrow.evaluate("e=>getComputedStyle(e,'::before').transform")
    page.locator("#calendar-toggle").click()
    expect(page.locator("#calendar-toggle")).to_have_attribute("aria-expanded","true")
    page.wait_for_timeout(200)
    assert arrow.bounding_box()["x"]==x
    assert arrow.evaluate("e=>getComputedStyle(e,'::before').transform")!=before
    page.locator("#calendar-toggle").click()
    page.evaluate("mockBankedFixture()");page.locator("#check").click()
    expect(page.locator("#reset-action")).to_be_visible()
    assert not bank.evaluate("e=>e.classList.contains('banked-needed')")
    page.evaluate("mockBankedExhausted()");page.locator("#check").click()
    expect(bank).to_have_class("card banked banked-needed")
    if scheme=="dark" and lang=="zh-TW" and os.environ.get("TEST_SCREENSHOT_DIR"):
     page.evaluate("document.querySelector('#page-status').scrollTop=0")
     page.screenshot(path=str(Path(os.environ["TEST_SCREENSHOT_DIR"])/"cc48-dark.png"))
    page.evaluate("mockGlobalFixture()");page.locator("#check").click()
    expect(page.locator("#global-reset-source")).to_be_visible()
    assert abs(arrow.bounding_box()["x"]-x)<1, "announcement moves disclosure arrow"
    assert page.locator("#calendar-toggle").evaluate("e=>e.scrollWidth<=e.clientWidth+1")
    page.close()
  browser.close()
finally:server.shutdown()
print("Actual canvas grids, stable disclosure arrows, and exhausted-quota banked emphasis passed in both languages/themes")
