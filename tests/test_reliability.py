#!/usr/bin/env python3
"""Real-life trouble: sleeping phone, slow or rebooting TV, lost Wi-Fi. Runs the app's core against a fake TV.

    python3 tests/test_reliability.py            all of it, about 7 minutes (ONLY="two Wi-Fis" runs what matches)

The rule being tested: an already-allowed phone must NEVER be told to pair again, never cause a popup, and a
button press must reach the TV exactly once. Freezing the process (SIGSTOP) is what Android does to a sleeping app.
"""
import json, os, signal, subprocess, sys, threading, time, urllib.request

import rig
from rig import CFG, TMP, check, get, tv

DIARY = os.path.join(TMP, "diary.txt")
ONLY = os.environ.get("ONLY", "")
app = None


def api(path, data=None, timeout=60):
    return get("http://127.0.0.1:8767" + path, data, timeout)


def status():
    return api("/api/status")["status"]


def press(key="KEY_VOLUP"):
    t0 = time.monotonic()
    r = api("/api/key", {"key": key})
    r["took"] = round(time.monotonic() - t0, 2)
    return r


def says_pair(x):
    """Would the person be told to pair / allow? Works on a status or on the reply to a button press."""
    text = json.dumps(x).lower()
    return bool(x.get("needs_pairing")) or x.get("auth") in ("refused", "waiting", "unpaired") or "tap pair" in text


def life(event):
    urllib.request.urlopen("http://127.0.0.1:8767/life?event=" + event, timeout=5).read()


def start_app(token="GOODTOKEN", trusted=True, shipped=None):
    global app
    if token is not None:
        rig.settings(token, trusted)
    app = rig.start(APP, **({"TVREMOTE_DEFAULTS": json.dumps(shipped)} if shipped else {}))


def stop_app():
    try:
        app.send_signal(signal.SIGCONT)
        app.kill()
    except OSError:
        pass
    app.wait()


def connected(seconds=12):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        s = status()
        if s["connected"]:
            return s
        time.sleep(0.3)
    return s


def freeze(seconds, meanwhile=None):
    app.send_signal(signal.SIGSTOP)
    if meanwhile:
        meanwhile()
    time.sleep(seconds)
    app.send_signal(signal.SIGCONT)


def fresh(**q):
    """A clean, healthy TV with this phone already allowed."""
    base = dict(reset=1, forget=1, mode="ignore", wol=0, hello=0.3, flaky=0, mute=0, net="on", rest="ok", power="on", ping=2, app="none", strict=0)
    base.update(q)
    tv(**base)


def scenario(title):
    if ONLY and ONLY not in title:
        return False
    print("- " + title, flush=True)
    return True


def watch(seconds, every=0.5):
    """Poll like the open page does and collect every status seen."""
    out, end = [], time.monotonic() + seconds
    while time.monotonic() < end:
        out.append(status())
        time.sleep(every)
    return out


def main():
    if scenario("open the app and press a button at once"):
        fresh(); start_app(); r = press()
        check("the very first press works", r.get("ok") and tv()["keys"] == 1, (r, tv()))
        check("...and nothing mentions pairing", not says_pair(r), r); stop_app()

    if scenario("slow TV: takes 8 s to say hello (busy, or just switched on)"):
        fresh(hello=8); start_app(); seen = watch(7); r = press(); s = connected()
        bad = [x["auth"] for x in seen if says_pair(x)]
        check("never says pair while the TV is slow", not bad and not says_pair(r), (bad, r))
        check("connects when the TV is ready, without a popup", s["connected"] and tv()["popups"] == 0, (s["auth"], tv())); stop_app()

    if scenario("phone sleeps past the TV's patience, then a button is pressed at once"):
        fresh(); start_app(); connected(); press(); before = tv()["keys"]
        freeze(7); r = press(); time.sleep(0.4)
        check("the press reaches the TV exactly once", r.get("ok") and tv()["keys"] == before + 1, (r, before, tv()))
        check("...and nothing mentions pairing", not says_pair(r) and not says_pair(status()), r); stop_app()

    if scenario("link lost without a goodbye (Wi-Fi gap), app still open"):
        fresh(); start_app(); connected(); press(); before = tv()["keys"]
        tv(mute=1); time.sleep(3.5)
        r = {}
        th = threading.Thread(target=lambda: r.update(press())); th.start(); time.sleep(1.2); tv(mute=0); th.join()
        time.sleep(0.4)
        check("a press is not lost into a dead link", r.get("ok") and tv()["keys"] == before + 1 and r["took"] < 6, (r, before, tv())); stop_app()

    if scenario("phone falls asleep in the middle of connecting"):
        fresh(hello=4); start_app(); status(); time.sleep(0.8)
        freeze(8, meanwhile=lambda: (time.sleep(1), tv(kick=1), tv(hello=0.3)))
        time.sleep(1); s = connected()
        check("waking up is not mistaken for the TV refusing", not says_pair(s) and s["connected"], (s["auth"], s["connected"]))
        r = press(); check("buttons work", r.get("ok"), r); check("no popup", tv()["popups"] == 0, tv()); stop_app()

    for how in ("timeOut", "unauthorized", "close"):
        if scenario(f"TV hiccup while starting up: answers '{how}' once to a known phone"):
            fresh(flaky=1, how=how); start_app(); seen = watch(9)
            check("recovers by itself", seen[-1]["connected"], (seen[-1]["auth"], seen[-1]["connected"]))
            check("never says pair", not [1 for x in seen if says_pair(x)], sorted({x["auth"] for x in seen}))
            r = press(); check("buttons work", r.get("ok"), r); stop_app()

    if scenario("TV's info page stops answering while the remote link is fine"):
        fresh(); start_app(); connected(); tv(rest="slow"); before = tv()["keys"]
        r = press(); r2 = api("/api/power", {}); time.sleep(0.3); log = tv()["log"]
        check("buttons still work quickly", r.get("ok") and r["took"] < 2, r)
        check("Power sends the power key, not a wake-up signal", "KEY_POWER" in log, (r2, log[-3:]))
        s = status(); check("still shown as connected", s["connected"] and s["reachable"], (s["connected"], s["reachable"])); stop_app()

    if scenario("TV switched off and on again"):
        fresh(); start_app(); connected(); tv(net="off"); watch(4); r = press()
        check("while off, a press says so (not 'pair')", not r.get("ok") and not says_pair(r), r)
        tv(net="on", flaky=2, how="close", hello=2); t0 = time.monotonic(); seen = []
        while time.monotonic() - t0 < 25:
            seen.append(status())
            if seen[-1]["connected"]:
                break
            time.sleep(0.5)
        check("reconnects by itself after a rough start", seen[-1]["connected"], (seen[-1]["auth"], round(time.monotonic() - t0)))
        check("never says pair, no popup", not [1 for x in seen if says_pair(x)] and tv()["popups"] == 0, (sorted({x["auth"] for x in seen}), tv()))
        r = press(); check("buttons work", r.get("ok"), r); stop_app()

    if scenario("fast presses while still connecting"):
        fresh(hello=1.5); start_app(); res = []
        keys = ["KEY_1", "KEY_2", "KEY_3", "KEY_4"]
        ths = []
        for k in keys:
            th = threading.Thread(target=lambda k=k: res.append(press(k))); th.start(); ths.append(th); time.sleep(0.12)
        [t.join() for t in ths]; time.sleep(0.3)
        check("all arrive once, in order", tv()["log"] == keys, (tv()["log"], res)); stop_app()

    if scenario("ten impatient taps at a TV that is off"):
        fresh(); start_app(); connected(); tv(net="off"); time.sleep(5); t0 = time.monotonic(); res = []
        ths = [threading.Thread(target=lambda: res.append(press())) for _ in range(10)]
        [(th.start(), time.sleep(0.1)) for th in ths]; [th.join() for th in ths]
        check("all ten are answered soon, not one after the other", len(res) == 10 and time.monotonic() - t0 < 12 and not any(r.get("ok") for r in res), (round(time.monotonic() - t0), res[:2]))
        tv(net="on"); s = connected(); time.sleep(1)
        check("none of them reaches the TV later", s["connected"] and tv()["keys"] == 0, (s["state"], tv()))
        r = press(); time.sleep(0.3); check("a new press works", r.get("ok") and tv()["keys"] == 1, (r, tv())); stop_app()

    shipped = {"ip": "127.0.0.1", "udn": "uuid:fake", "mac": "00:00:00:00:00:01", "token": "GOODTOKEN"}
    if scenario("saved settings damaged or cleared"):
        fresh(); open(CFG, "w").write('{"ip":"127.0.0.1","tok'); start_app(token=None, shipped=shipped)
        r = press(); check("falls back to what the app shipped with and works", r.get("ok"), r); stop_app()
        open(CFG, "w").write("garbage"); start_app(token=None); r = press()
        check("with nothing to fall back to: a clear message, no crash", "error" in r and "Exception" not in r["error"], r); stop_app()

    if scenario("update from version 1.4: token the TV gave this phone, slow TV"):
        fresh(hello=8); json.dump({**shipped, "token": "GOODTOKEN"}, open(CFG, "w"))
        start_app(token=None, shipped={**shipped, "token": "SHIPPEDONE"}); seen = watch(7)
        check("treated as an allowed phone: never says pair", not [1 for x in seen if says_pair(x)], sorted({x["auth"] for x in seen}))
        check("connects, no popup", connected()["connected"] and tv()["popups"] == 0, tv()); stop_app()

    if scenario("leave the app and come back"):
        fresh(); start_app(); connected(); press(); life("event=background"); time.sleep(4)
        check("says goodbye to the TV instead of vanishing", tv()["goodbyes"] == 1 and not status()["connected"], tv())
        n = tv()["connections"]; time.sleep(4)
        check("stays quiet in the background", tv()["connections"] == n, tv())
        life("event=foreground"); before = tv()["keys"]; r = press(); time.sleep(0.3)
        check("first press after coming back works at once", r.get("ok") and tv()["keys"] == before + 1 and r["took"] < 2, r)
        life("event=background"); life("event=foreground"); time.sleep(3.5)
        check("a quick switch away and back keeps the link", tv()["goodbyes"] == 1 and status()["connected"], tv()); stop_app()

    if scenario("TV takes the call but hangs"):
        fresh(flaky=1, how="hang"); start_app(); s = connected(28)
        check("gives up on the hung call and gets through", s["connected"] and tv()["popups"] == 0, (s["state"], tv())); stop_app()

    if scenario("phone changes Wi-Fi access point"):
        fresh(); start_app(); connected(); before = tv()["keys"]; tv(kick=1); life("event=network"); r = press(); time.sleep(0.3)
        check("next press works, once", r.get("ok") and tv()["keys"] == before + 1, (r, tv())); stop_app()

    if scenario("Power: TV fully off"):
        fresh(); start_app(); connected(); tv(net="off"); time.sleep(6)
        s = status(); check("shown as off/unreachable", s["state"] == "offline", s["state"])
        r = api("/api/power", {}); check("wakes the TV", r.get("ok") and r.get("waking"), r)
        s = status(); check("says it is waking the TV meanwhile", s["state"] == "waking", s["state"])
        time.sleep(3); tv(net="on", flaky=1, how="close"); s = connected(12)
        check("reconnects by itself once the TV is up", s["connected"] and not says_pair(s), (s["state"], tv())); stop_app()

    if scenario("Power: TV doesn't wake up"):
        fresh(net="off"); start_app(); time.sleep(5); api("/api/power", {}); time.sleep(33); s = status()
        check("says so in plain words, and stops trying", s["state"] == "offline" and "didn't wake up" in (s["notice"] or ""), (s["state"], s["notice"])); stop_app()

    if scenario("Power tapped twice quickly"):
        fresh(); start_app(); connected(); api("/api/power", {}); r = api("/api/power", {}); time.sleep(0.3)
        check("only one power key is sent", tv()["log"].count("KEY_POWER") == 1, (r, tv()["log"])); stop_app()

    if scenario("diary"):
        fresh(); open(DIARY, "w").close(); start_app(); connected(); press(); text = api("/api/log")["log"]
        check("explains what happened, without secrets", "connected in" in text and "GOODTOKEN" not in text and "VOLUP" not in text, text[-300:]); stop_app()

    if scenario("two Wi-Fis: to the TV the phone is another phone on each"):
        A, B = "event=network&ip=127.0.0.2&band=5", "event=network&ip=127.0.0.3&band=2"
        fresh(mode="allow", after=6, strict=1, own="127.0.0.2"); os.environ.update(TVREMOTE_WIFI_IP="127.0.0.2", TVREMOTE_WIFI_BAND="5")
        start_app(trusted=False); s = connected(); check("known on the first Wi-Fi, no popup", s["connected"] and tv()["popups"] == 0, (s["state"], tv()))
        life(B); tv(kick=1); seen = watch(9); check("second Wi-Fi: the TV asks once, and Allow works", seen[-1]["connected"] and tv()["popups"] == 1, (seen[-1]["state"], tv()))
        check("...and the screen says why", any(x["state"] == "asking" and x["new_wifi"] for x in seen), [(x["state"], x["new_wifi"]) for x in seen][::4])
        for i in range(4):
            for w in (A, B):
                life(w); tv(kick=1); r = press(); s = connected()
                if not (r.get("ok") and s["connected"]): break
        check("switching back and forth 8 times: never asks again, first press works", r.get("ok") and s["connected"] and tv()["popups"] == 1, (r, s["state"], tv()))
        stop_app(); start_app(token=None); s = connected(); r = press(); check("same after restarting the app on either Wi-Fi", r.get("ok") and tv()["popups"] == 1, (s["state"], tv()))
        life(B); tv(kick=1); r = press(); check("...and on the other one", r.get("ok") and tv()["popups"] == 1, (r, tv())); stop_app()
        for k in ("TVREMOTE_WIFI_IP", "TVREMOTE_WIFI_BAND"): os.environ.pop(k)

    if scenario("the router gives the phone a new address on the same Wi-Fi"):
        fresh(); os.environ.update(TVREMOTE_WIFI_IP="127.0.0.2", TVREMOTE_WIFI_BAND="5"); start_app(); connected()
        life("event=network&ip=127.0.0.9&band=5"); tv(kick=1, hello=8); seen = watch(7); check("still a known phone: never says pair", not [1 for x in seen if says_pair(x)], sorted({x["auth"] for x in seen}))
        check("connects, no popup", connected()["connected"] and tv()["popups"] == 0, tv()); stop_app()
        for k in ("TVREMOTE_WIFI_IP", "TVREMOTE_WIFI_BAND"): os.environ.pop(k)

    if scenario("update from 2.1 (one key, Wi-Fi not noted), then the other Wi-Fi"):
        fresh(mode="allow", after=2, strict=1, own="127.0.0.2", hello=7); os.environ.update(TVREMOTE_WIFI_IP="127.0.0.2", TVREMOTE_WIFI_BAND="5")
        start_app(); seen = watch(6); check("the key it has is trusted, even if the TV is slow", not [1 for x in seen if says_pair(x)], sorted({x["auth"] for x in seen}))
        connected(); tv(hello=0.3); life("event=network&ip=127.0.0.3&band=2"); tv(kick=1); s = connected(); life("event=network&ip=127.0.0.2&band=5"); tv(kick=1); s = connected()
        check("one Allow for the other Wi-Fi, and the first key is kept", s["connected"] and tv()["popups"] == 1, (s["state"], tv())); stop_app()
        for k in ("TVREMOTE_WIFI_IP", "TVREMOTE_WIFI_BAND"): os.environ.pop(k)

    if scenario("the TV really has forgotten this phone"):
        fresh(mode="ignore"); start_app(token="FORGOTTEN"); seen = watch(40, 1)
        check("asks on the TV once, not over and over", tv()["popups"] == 1, tv())
        check("then says so honestly, with the Pair button", seen[-1]["auth"] == "refused", seen[-1]["auth"])
        tv(mode="allow", after=1); r = api("/api/pair", {}); s = connected()
        check("Pair + Allow fixes it", r.get("ok") and s["connected"] and tv()["popups"] == 2, (r, tv())); stop_app()


rig.start_fake_tv()
APP = rig.java_client(DIARY)
try:
    main()
finally:
    if app and app.poll() is None:
        stop_app()
rig.finish()
