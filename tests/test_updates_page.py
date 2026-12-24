#!/usr/bin/env python3
"""What the page shows about updates. Android's side is played by a small stand-in; everything else is the real page and core.

    python3 tests/test_updates_page.py
"""
import json

from playwright.sync_api import sync_playwright

import rig
from rig import SHOTS, check

ANDROID = """
window.said = []; window.fakeUpdate = %s;
window.TVNative = {
  call(id, method, path, body) { fetch(path, method === 'GET' ? {} : {method, body, headers: {'X-Remote': '1'}}).then(r => r.text()).then(t => window.__tvDone(id, t)); },
  haptic() {}, getVolumeKeys: () => true, setVolumeKeys() {}, version: () => '2.3.0', getLook: () => '{"look":"%s","told":true}', setLook() {}, isDark: () => true, setBars() {}, share() {},
  update: () => JSON.stringify(window.fakeUpdate), updateLook() { said.push('look'); }, updateInstall() { said.push('install'); },
  updateAuto(on) { said.push('auto ' + on); window.fakeUpdate.auto = on; }, updateSeen() { said.push('seen'); }, openProject() { said.push('project'); },
};"""
IDLE = {"state": "idle", "current": "2.3.0", "version": None, "notes": "", "percent": 0, "error": "", "auto": True, "allowed": False, "silent": False, "from": ""}
READY = {**IDLE, "state": "ready", "version": "2.4.0", "notes": "## New\n- **Faster** start"}

rig.start_fake_tv()
rig.settings()
app = rig.start(rig.java_client())
try:
    with sync_playwright() as p:
        b, errs = rig.browser(p), []

        def page(update, look="a", w=390, h=844):
            c = b.new_context(viewport={"width": w, "height": h}, device_scale_factor=2, has_touch=True, is_mobile=True, color_scheme="dark")
            c.add_init_script(ANDROID % (json.dumps(update), look))
            pg = c.new_page()
            pg.on("pageerror", lambda e: errs.append(str(e)))
            pg.goto(rig.APP + "/")
            if rig.phone_font():
                pg.add_style_tag(content=rig.phone_font())
            pg.wait_for_function("document.querySelector('#dot').classList.contains('ok')", timeout=15000)
            return pg

        def change(pg, **u):
            pg.evaluate("u => { Object.assign(window.fakeUpdate, u); window.__tvUpdate(); }", u)

        said = lambda pg: pg.evaluate("said")
        text = lambda pg: pg.text_content("#updateText")

        pg = page(IDLE)
        check("nothing to update: no bar", not pg.is_visible("#updateBar"))
        pg.click("#brand"); pg.wait_for_timeout(400)
        check("settings name the version and who made it", "2.3.0" in text(pg) and "Rahul Ban" in pg.text_content("#about"), (text(pg), pg.text_content("#about")))
        pg.click("#updateBtn"); check("Check for updates asks the app to look", said(pg) == ["look"], said(pg))
        change(pg, state="downloading", version="2.4.0", percent=40)
        check("shows the download", "40%" in text(pg) and pg.is_disabled("#updateBtn"), text(pg))
        pg.click("#autoUpdate"); check("automatic updates can be turned off", "auto false" in said(pg) and pg.get_attribute("#autoUpdate", "aria-checked") == "false", said(pg))
        pg.click("#project"); check("the project link opens the project", said(pg)[-1] == "project", said(pg))
        pg.locator("#updates").scroll_into_view_if_needed(); pg.wait_for_timeout(300); pg.screenshot(path=f"{SHOTS}/update-settings.png")
        pg.context.close()

        for look in "abc":
            pg = page(READY, look)
            check(f"{look}: ready, but Android wants a yes: a bar says so", pg.is_visible("#updateBar") and "2.4.0" in pg.inner_text("#updateBar") and "once" in pg.inner_text("#updateBar"), pg.inner_text("#updateBar"))
            m = pg.evaluate("(() => { const m = document.querySelector('main'); return m.scrollHeight - m.clientHeight; })()")
            check(f"{look}: the remote still fits under it", m <= 1, m)
            pg.wait_for_timeout(300); pg.screenshot(path=f"{SHOTS}/update-bar-{look}.png")
            pg.click("#updateBarBtn"); check(f"{look}: Update installs", said(pg) == ["install"], said(pg))
            pg.context.close()

        pg = page({**READY, "allowed": True, "silent": True})
        check("when it can install by itself, nothing bothers the person", not pg.is_visible("#updateBar"))
        check("...and settings say when", "leave the app" in text(pg), text(pg))
        check("release notes are shown as plain text", pg.text_content("#updateNotes") == "New\n- Faster start", pg.text_content("#updateNotes"))
        change(pg, notes="<img src=x onerror=window.hacked=1>"); pg.wait_for_timeout(200)
        check("and never run as code", not pg.evaluate("window.hacked"))
        change(pg, state="error", error="Couldn't get the update. Is the internet working?")
        check("a failed check says so", "internet" in text(pg), text(pg)); pg.context.close()

        pg = page({**IDLE, "from": "2.2"})
        check("after an update: says so once", "Updated to version 2.3.0" in pg.inner_text("#toast") and said(pg) == ["seen"], (pg.inner_text("#toast"), said(pg)))
        pg.context.close()
        check("no page errors", not errs, errs)
        b.close()
finally:
    app.kill()
rig.finish()
