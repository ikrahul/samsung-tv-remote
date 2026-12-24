#!/usr/bin/env python3
"""Typing from the phone, in a browser: the real page with the app's core or the web server, against the fake TV.

    python3 tests/test_typing_page.py java|python
"""
import sys

from playwright.sync_api import sync_playwright

import rig
from keyboards import MAKE, FakeKeyboard, HotstarKeyboard, NetflixKeyboard
from rig import SHOTS, check, tv

YT, NETFLIX, PRIME, COUCH = "111299001912", "3201907018807", "3201910019365", "CouchTV001.CouchTV"
IMPL = sys.argv[1] if len(sys.argv) > 1 else "java"
MAKE["Hotstar"], MAKE["Netflix"] = HotstarKeyboard, NetflixKeyboard


def replay(name):
    kbd = MAKE[name]()
    for k in log():
        if k.startswith("KEY_"): kbd._press(k)
    return kbd

def log():
    return tv(log=1)["log"]

def youtube_box(keys):
    kbd = FakeKeyboard()
    for k in keys:
        if k.startswith("KEY_"): kbd.press(k)
    return kbd


rig.start_fake_tv()
rig.settings()
app = rig.start(rig.java_client() if IMPL == "java" else rig.python_client(), TVREMOTE_KEY_DELAY="0.04")
try:
    with sync_playwright() as p:
        b = rig.browser(p)
        pg = b.new_context(viewport={"width": 390, "height": 844}, device_scale_factor=1, has_touch=True, is_mobile=True).new_page()
        errs = []; pg.on("pageerror", lambda e: errs.append(str(e)))
        pg.goto("http://127.0.0.1:8767/"); pg.wait_for_timeout(2500)
        title = lambda: pg.inner_text("#kbTitle")
        state = lambda: pg.inner_text("#kbstate")
        start = lambda: pg.is_visible("#kbstart")
        def type_(text):
            pg.click("#txt"); pg.keyboard.type(text, delay=60)
        def arrow(d):                          # the arrows are slices of a ring: aim at the arrow, not at the middle
            sel = f"#pane-type .navpad [data-key='KEY_{d}']"; b = pg.locator(sel).bounding_box(); x, y = {"UP": (.5, .13), "DOWN": (.5, .87), "LEFT": (.13, .5), "RIGHT": (.87, .5)}[d]
            pg.click(sel, position={"x": b["width"] * x, "y": b["height"] * y})
        def settle(ms=3500):
            pg.wait_for_timeout(ms)

        tv(app=YT); pg.click('.tab[data-tab="type"]'); settle(2500)
        check("no mode switch on the page", pg.locator("[data-mode]").count() == 0)
        check("YouTube detected, nothing to tap", title() == "YouTube" and not start(), (title(), state()))
        pg.screenshot(path=f"{SHOTS}/kb-youtube.png")
        tv(reset=1); type_("hello world"); settle(5000)
        k = youtube_box(log())
        check("just typing works in YouTube (no Ready/Start needed)", k.field == "hello world" and not k.escaped, (k.field, k.escaped, state()))

        pg.press("#txt", "Enter"); settle(4000)
        check("Enter runs the search", youtube_box(log()).submitted, state())
        check("after a search it asks for Start", start() and "Search sent" in state(), state())
        n = len(log()); type_("zz"); settle(2000)
        check("typing without Start presses nothing on the TV", len(log()) == n, log()[n:])
        pg.screenshot(path=f"{SHOTS}/kb-searched.png")
        pg.click("#kbstart"); settle(500); tv(reset=1); type_("esp32"); settle(5000)
        k = youtube_box(log())
        check("Start, then typing letters and digits works", k.field == "esp32" and not k.escaped, (k.field, k.escaped, state()))

        arrow("DOWN"); settle(2500)
        check("moving the highlight by hand is noticed", start() and "highlight" in state().lower(), state())
        n = len(log()); type_("q"); settle(2000)
        check("...and it presses nothing until Start", len(log()) == n, log()[n:])

        tv(app="3201807016597"); settle(3500)
        check("switching to an unmapped app changes the keyboard by itself", title() == "Apple TV" and not start() and pg.input_value("#txt") == "", (title(), pg.input_value("#txt")))
        tv(reset=1); type_("abc"); settle(1500)
        got = log()
        check("other apps get the TV text command, no arrow presses", got and got[-1] == "TEXT:abc" and not any(x.startswith("KEY_") for x in got), got)

        tv(app="none"); settle(3500); tv(ime="start"); settle(3500)
        check("TV's own keyboard is shown as open", title() == "TV keyboard is open", (title(), state()))
        tv(reset=1); type_("wifi pass"); settle(1500)
        check("text goes to the TV keyboard", log() and log()[-1] == "TEXT:wifi pass", log())
        tv(ime="end"); settle(3000)

        pg.fill("#txt", ""); tv(app="none"); settle(3000); tv(reset=1, app=YT)
        type_("fast"); settle(6000)            # typed before the page has noticed YouTube opened
        k = youtube_box(log())
        check("typing right as YouTube opens keeps every letter", k.field == "fast" and pg.input_value("#txt") == "fast", (k.field, pg.input_value("#txt"), log()[:6]))
        for name, app_id, home, text in (("Prime Video", PRIME, "a", "the boys 4"), ("Netflix", NETFLIX, "a", "dark 90s"), ("Couch TV", COUCH, "q", "inception 2")):
            tv(app="none", couch=0); settle(3000)
            if name == "Couch TV":
                tv(couch=1); settle(3500)
                check("Couch TV (never reported visible): offered as a button next to Hotstar",
                      pg.locator("#kbpick button").all_inner_texts() == ["Couch TV", "Hotstar"] and "In Couch TV or Hotstar?" in state(), (title(), state()))
                pg.screenshot(path=f"{SHOTS}/kb-pick.png")
                tv(reset=1); type_("x"); settle(2000)
                check("...and nothing is steered before Start", not any(k.startswith("KEY_") for k in log()), log())
                pg.fill("#txt", ""); pg.click('#kbpick button[data-app="Couch TV"]'); settle(2500)
                check("picking Couch TV switches the box to it", title() == "Couch TV" and not start() and not pg.is_visible("#kbpick"), (title(), state()))
            else:
                tv(app=app_id); settle(3500)
                check(f"{name}: detected by itself, nothing to tap", title() == name and not start() and f"({home} highlighted)" in state() and pg.input_value("#txt") == "", (title(), state()))
            tv(reset=1); type_(text); settle(7000); k = replay(name)
            check(f"{name}: just typing puts the text in its search box", k.field == text and not k.escaped, (k.field, k.escaped[:3], state()))
            pg.screenshot(path=f"{SHOTS}/kb-{home}.png")
            pg.press("#txt", "Backspace"); settle(2500); k = replay(name)
            check(f"{name}: backspace on the phone deletes on the TV", k.field == text[:-1] and not k.escaped, k.field)
            n = len(log()); pg.press("#txt", "Enter"); settle(2000)
            check(f"{name}: Enter presses nothing, no Start asked", len(log()) == n and not start(), (log()[n:], state()))
            arrow("RIGHT"); settle(2500)
            check(f"{name}: after a manual move it asks for Start on {home}", start() and f"on {home}" in state(), state())
            pg.click("#kbstart"); settle(600); tv(reset=1); type_("dune"); settle(5000); k = replay(name)
            check(f"{name}: Start, then types again", k.field == "dune" and not k.escaped, (k.field, k.escaped[:3]))
        pg.click("#pane-type .navpad [data-key='KEY_HOME']"); settle(3500)
        check("pressing Home leaves Couch TV typing; it's only offered again", title() == "TV keyboard" and "In Couch TV or Hotstar?" in state(), (title(), state()))

        tv(app="none", couch=0); settle(3500)
        check("Hotstar offered when nothing the TV reports is on screen", pg.locator("#kbpick button").all_inner_texts() == ["Hotstar"], (title(), state()))
        pg.fill("#txt", ""); pg.click('#kbpick button[data-app="Hotstar"]'); settle(2500); tv(reset=1); type_("ab 90 m"); settle(8000); k = replay("Hotstar")
        check("Hotstar: typing across both pages", k.field == "ab 90 m" and not k.escaped, (k.field, k.escaped[:3], state()))
        pg.press("#txt", "Backspace"); settle(3000); k = replay("Hotstar")
        check("Hotstar: backspace deletes on the TV", k.field == "ab 90 " and not k.escaped, k.field)
        arrow("LEFT"); settle(2500)
        check("Hotstar: after a manual move it asks for Start on A", start() and "on A" in state(), state())

        check("no page errors", not errs, errs)
        b.close()
finally:
    app.kill()
rig.finish()
