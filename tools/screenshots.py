#!/usr/bin/env python3
"""Takes the pictures for the Readme from the real page (docs/screenshots).

    python3 tools/screenshots.py          UI_FONT=/path/to/font.ttf makes the text look like on a Samsung phone
"""
import base64, json, os, sys

os.environ.update(FAKETV_NAME="Living Room TV", FAKETV_MODEL="BU8000")
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tests"))
import rig
from playwright.sync_api import sync_playwright

OUT = os.path.join(ROOT, "docs", "screenshots")
YOUTUBE = "111299001912"
os.makedirs(OUT, exist_ok=True)
rig.start_fake_tv()
rig.settings()
app = rig.start(rig.java_client())
rig.tv(app=YOUTUBE)
SWIPE = """() => { const cv = document.querySelector('#touch canvas'), w = cv.offsetWidth, h = cv.offsetHeight, p = [];
  for (let i = 0; i <= 26; i++) p.push([w * .28 + w * .44 * i / 26, h * .5 - Math.sin(i / 26 * 3) * 12]); trail(cv, p); light('r'); document.querySelector('.say').style.opacity = 0; }"""

with sync_playwright() as p:
    b = rig.browser(p)

    def shot(look, tab="remote", dark=True, before=None, off=False, **prefs):
        c = b.new_context(viewport={"width": 390, "height": 844}, device_scale_factor=2, has_touch=True, is_mobile=True, color_scheme="dark" if dark else "light")
        c.add_init_script("localStorage.tvlook = %s" % json.dumps(json.dumps({"look": look, "told": True, **prefs})))
        pg = c.new_page()
        pg.goto(rig.APP + "/")
        if rig.phone_font():
            pg.add_style_tag(content=rig.phone_font())
        pg.wait_for_function("document.querySelector('#dot').classList.contains('ok') && document.querySelectorAll('#apps .mark img').length > 4", timeout=20000)
        pg.evaluate("t => showTab(t)", tab)
        pg.wait_for_function("liveApp === 'YouTube'", timeout=20000)
        if off:
            rig.tv(net="off")
            pg.wait_for_function("document.body.classList.contains('tvoff')", timeout=30000)
        if before:
            before(pg)
        pg.wait_for_timeout(600)
        png = pg.screenshot()
        c.close()
        if off:
            rig.tv(net="on")
        return png

    def board(name, shots, background="#e9e9ed"):
        """Several phones side by side in one picture."""
        imgs = "".join(f'<img src="data:image/png;base64,{base64.b64encode(s).decode()}">' for s in shots)
        pg = b.new_page(viewport={"width": 1600, "height": 900}, device_scale_factor=1.5)
        pg.set_content(f"<style>#b{{display:inline-flex;gap:26px;padding:30px;background:{background}}}img{{height:560px;border-radius:28px;box-shadow:0 12px 30px -12px rgba(20,20,40,.45)}}</style><div id=b>{imgs}</div>")
        pg.wait_for_timeout(200)
        pg.locator("#b").screenshot(path=os.path.join(OUT, name), type="jpeg", quality=88)
        pg.close()

    def typing(pg):
        pg.click("#txt")
        pg.keyboard.type("interstellar", delay=40)
        pg.wait_for_timeout(2500)

    board("looks.jpg", [shot("a"), shot("b"), shot("c", before=lambda pg: pg.evaluate(SWIPE))])
    board("screens.jpg", [shot("a", "type", before=typing), shot("a", "apps"), shot("a", "more"), shot("a", off=True)])
    board("choose.jpg", [shot("a", dark=False), shot("b", toneB="dark"), shot("a", before=lambda pg: pg.click("#brand"))])
    b.close()
app.kill()
print(os.listdir(OUT))
