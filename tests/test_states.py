#!/usr/bin/env python3
"""What the page SAYS in every connection state: the real page and the app's core, against the fake TV.

    python3 tests/test_states.py                   screenshots go to tests/.build/shots
"""
import time

from playwright.sync_api import sync_playwright

import rig
from rig import SHOTS, check, tv

app = None


def start(token="GOODTOKEN", trusted=True, **more):
    global app
    rig.settings(token, trusted, **more)
    app = rig.start(APP)


def stop():
    app.kill()
    app.wait()


rig.start_fake_tv()
APP = rig.java_client()
try:
    with sync_playwright() as p:
        b = rig.browser(p)
        errs = []

        def page():
            pg = b.new_context(viewport={"width": 390, "height": 844}, device_scale_factor=2, has_touch=True, is_mobile=True).new_page()
            pg.on("pageerror", lambda e: errs.append(str(e)))
            pg.goto("http://127.0.0.1:8767/")
            return pg

        sub = lambda: pg.inner_text("#tvsub")
        banner = lambda: pg.inner_text("#bannertext") if pg.is_visible("#banner") else ""
        toast = lambda: pg.inner_text("#toast")
        everything = lambda: f"{sub()} | {banner()} | {toast()}"

        def until(cond, seconds):
            end = time.monotonic() + seconds
            while time.monotonic() < end:
                if cond():
                    return True
                pg.wait_for_timeout(150)
            return False

        def shot(name):
            pg.screenshot(path=f"{SHOTS}/state-{name}.png")

        print("--- slow TV, a button pressed at once (the reported bug)")
        tv(reset=1, forget=1, hello=5); start(); pg = page()
        pg.click("[data-key='KEY_VOLUP']"); said = []
        end = time.monotonic() + 7
        while time.monotonic() < end:
            said.append(everything()); pg.wait_for_timeout(200)
            if len(said) == 10:
                shot("connecting")
        check("never mentions pairing or Allow", not [x for x in said if "pair" in x.lower() or "allow" in x.lower()], sorted(set(said)))
        check("says it's connecting meanwhile", any("onnecting" in x for x in said), sorted(set(said)))
        check("then: Connected, and the press arrived once", until(lambda: sub() == "Connected", 5) and tv()["keys"] == 1, (sub(), tv()))
        shot("connected")

        print("--- settings sheet and the log")
        pg.click("#tvsub"); pg.wait_for_timeout(700); shot("settings")
        check("the log can be shared from settings", pg.is_visible("#shareLog"), "")
        pg.keyboard.press("Escape"); pg.wait_for_timeout(500)

        print("--- TV off, then Power")
        tv(net="off"); check("shown as off / not answering", until(lambda: sub() not in ("Connected",) and "onnecting" not in sub(), 15), everything())
        print("      says:", everything()); shot("offline")
        check("still nothing about pairing", "pair" not in everything().lower(), everything())
        pg.click("[data-key='KEY_VOLUP']"); pg.wait_for_timeout(4500); print("      a press says:", toast())
        check("a press explains it", "Power" in toast(), toast())
        pg.click("[data-power]:visible >> nth=0"); check("Power: says it's waking the TV", until(lambda: "Waking" in sub(), 5), everything()); shot("waking")
        tv(net="on", hello=0.3); check("connected by itself once it's up", until(lambda: sub() == "Connected", 15), everything())
        tv(power="standby"); check("standby is shown", until(lambda: "leep" in sub() or "tandby" in sub(), 12), everything())
        print("      says:", everything()); shot("standby"); tv(power="on")
        check("and gone again", until(lambda: sub() == "Connected", 12), everything())
        pg.context.close(); stop()

        print("--- a new phone: popup ignored, then Pair + Allow")
        tv(reset=1, forget=1, mode="ignore"); start(token="STALE", trusted=False); pg = page()
        check("asks to look at the TV", until(lambda: "Allow" in everything(), 15), everything()); print("      says:", everything()); shot("asking")
        check("after no answer: says so, with a Pair button", until(lambda: pg.is_visible("#pairbtn") and "Tap Pair" in banner(), 40), everything())
        print("      says:", everything()); shot("refused")
        tv(mode="allow", after=2); pg.click("#pairbtn")
        check("Pair + Allow: Connected", until(lambda: sub() == "Connected" and not pg.is_visible("#banner"), 20), everything())
        check("two popups in all (one automatic, one from Pair)", tv()["popups"] == 2, tv())
        pg.context.close(); stop()

        print("--- no TV set up")
        start(token="GOODTOKEN", ip=None); pg = page()
        check("says so and where to fix it", until(lambda: "TV" in sub() and "onnect" not in sub(), 10), everything()); print("      says:", everything()); shot("no-tv")
        check("no page errors", not errs, errs)
        b.close()
finally:
    if app and app.poll() is None:
        app.kill()
rig.finish()
