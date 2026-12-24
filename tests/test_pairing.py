#!/usr/bin/env python3
"""Pairing must be "Allow once, never again". Runs the real client code against a fake TV that counts popups.

    python3 tests/test_pairing.py java|python       the Android app's core | the web server (about 4 minutes each)
"""
import json, sys, time

import rig
from rig import CFG, api, check, tv

IMPL = sys.argv[1] if len(sys.argv) > 1 else "java"


def status():
    return api("/api/status")["status"]


def config(token):
    json.dump({"ip": "127.0.0.1", "udn": "uuid:fake", "token": token}, open(CFG, "w"))


def saved_token():
    return json.load(open(CFG)).get("token")


CLIENT = rig.java_client() if IMPL == "java" else rig.python_client()
app = None


def start_app():
    global app
    app = rig.start(CLIENT)


def stop_app():
    app.kill()
    app.wait()


def open_app_for(seconds):
    """Behave like the open page: poll status every 3 seconds. Returns the auth states seen."""
    seen, end = [], time.monotonic() + seconds
    while time.monotonic() < end:
        a = status()["auth"]
        if not seen or seen[-1] != a:
            seen.append(a)
        time.sleep(min(3, max(0, end - time.monotonic())))
    return seen


rig.start_fake_tv()
try:
    print("--- popup left unanswered")
    tv(reset=1, forget=1, mode="ignore"); config("STALE"); start_app()
    seen = open_app_for(10)
    for _ in range(4):
        r = api("/api/key", {"key": "KEY_VOLUP"})
    check("button presses while waiting add no popup and say what to do", tv()["popups"] == 1 and "Allow" in r.get("error", ""), (tv(), r))
    seen += open_app_for(30)
    check("exactly ONE popup in 40s with the app open", tv()["popups"] == 1, tv())
    check("state goes waiting -> refused", "waiting" in seen and seen[-1] == "refused", seen)
    r = api("/api/key", {"key": "KEY_VOLUP"}); open_app_for(7)
    check("after that it never asks again by itself", tv()["popups"] == 1 and r.get("needs_pairing"), (tv(), r))
    stop_app()

    for after in (12, 45):
        print(f"--- Allow pressed {after}s after the popup")
        tv(reset=1, forget=1, mode="allow", after=after); config("STALE"); start_app()
        open_app_for(after + 6)
        s = status()
        check("one popup only", tv()["popups"] == 1, tv())
        check("the Allow landed: token saved to storage", saved_token() not in (None, "STALE"), saved_token())
        check("connected afterwards", s["connected"] and s["auth"] == "ok", s)
        before = tv()["keys"]; r = api("/api/key", {"key": "KEY_VOLUP"}); time.sleep(0.3)
        check("buttons work", r.get("ok") and tv()["keys"] == before + 1, r)
        stop_app()

    print("--- close and reopen the app 5 times after allowing")
    tv(reset=1)
    for _ in range(5):
        start_app(); open_app_for(4)
        r = api("/api/key", {"key": "KEY_VOLUP"})
        stop_app()
        if not r.get("ok"):
            break
    check("5 relaunches: zero popups, all work", tv()["popups"] == 0 and r.get("ok"), (tv(), r))

    print("--- Deny, then the person taps Pair")
    tv(reset=1, forget=1, mode="deny"); config("STALE"); start_app()
    open_app_for(12)
    check("denied: one popup, no automatic retry", tv()["popups"] == 1 and status()["auth"] == "refused", (tv(), status()["auth"]))
    r = api("/api/pair", {})
    check("tapping Pair asks exactly once more", tv()["popups"] == 2 and not r.get("ok"), (tv(), r))
    tv(mode="allow", after=2)
    r = api("/api/pair", {}); open_app_for(7)
    check("Pair again + Allow: paired, token saved, no further popups",
          r.get("ok") and tv()["popups"] == 3 and saved_token() != "STALE", (tv(), r, saved_token()))
    r = api("/api/pair", {})
    check("Pair when already paired: no popup", r.get("already") and tv()["popups"] == 3, (tv(), r))
    stop_app()

    print("--- the TV itself says no at once (a phone it doesn't know)")
    tv(reset=1, forget=1, mode="deny", deny=0); config("STALE"); start_app(); open_app_for(15)
    check("tries at most once more, then waits for Pair", tv()["popups"] <= 2 and status()["auth"] == "refused", (tv(), status()["auth"]))
    stop_app(); tv(deny=4)

    print("--- a good token")
    tv(reset=1, forget=1, mode="ignore"); config("GOODTOKEN"); start_app(); open_app_for(8)
    r = api("/api/key", {"key": "KEY_VOLUP"})
    check("no popup at all, token unchanged", tv()["popups"] == 0 and r.get("ok") and saved_token() == "GOODTOKEN", (tv(), r))
    stop_app()

    print("--- TV in standby")
    tv(reset=1, forget=1, mode="ignore", power="standby"); config("STALE"); start_app(); open_app_for(10)
    check("opening the app doesn't make a sleeping TV pop up", tv()["popups"] == 0, tv())
    stop_app(); tv(power="on")
finally:
    if app and app.poll() is None:
        app.kill()
rig.finish()
