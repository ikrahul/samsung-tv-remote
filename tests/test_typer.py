#!/usr/bin/env python3
"""The typist: steering the on-screen keyboards of YouTube, Prime Video, Netflix, Couch TV and Hotstar (web server version).

The same key presses the TV would get go to simulated keyboards (keyboards.py).  python3 tests/test_typer.py
"""
import os
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "server"))
import tvremote as t
from keyboards import MAKE, FakeTV, HotstarKeyboard, NetflixKeyboard


def settle(typer, timeout=10):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        s = typer.status()
        if not s["busy"] and (s["typed"] == typer.target or not s["armed"]) and not typer.submit:
            return
        time.sleep(0.01)
    raise AssertionError(f"typer did not settle: {typer.status()}")


def check(name, cond, detail=""):
    print(("PASS  " if cond else "FAIL  ") + name + (f"  {detail}" if detail and not cond else ""))
    if not cond:
        check.failed = True


check.failed = False


def fresh():
    tv = FakeTV(); ty = t.OnScreenTyper(tv); ty.delay = 0; ty.arm()
    return tv, ty


tv, ty = fresh()
ty.set_text("hello world"); settle(ty)
check("types 'hello world' (letters + space)", tv.kb.field == "hello world", repr(tv.kb.field))
ty.set_text("hello word"); settle(ty)
check("edit: delete middle chars, retype", tv.kb.field == "hello word", repr(tv.kb.field))
ty.set_text("Hello Word-Test's"); settle(ty)
check("uppercase folded; '-' and apostrophe typed", tv.kb.field == "hello word-test's", repr(tv.kb.field))
check("never left the keyboard so far", not tv.kb.escaped, tv.kb.escaped)

# ---- numbers & symbols (second page) ----
tv, ty = fresh()
ty.set_text("esp32"); settle(ty)
check("'esp32': letters then digits (switches to the symbols page)", tv.kb.field == "esp32" and tv.kb.page == "sym", f"{tv.kb.field!r} {tv.kb.page}")
ty.set_text("esp32 g9"); settle(ty)
check("then a space, a letter (switches back), a digit", tv.kb.field == "esp32 g9", repr(tv.kb.field))
ty.set_text("esp32 g9"[:-1]); settle(ty)
check("backspace on the symbols page", tv.kb.field == "esp32 g", repr(tv.kb.field))
ty.set_text("x7 $5 (a)"); settle(ty)
check("mixed letters, digits, symbols, space", tv.kb.field == "x7 $5 (a)", repr(tv.kb.field))
check("never left the keyboard / pressed a wrong key", not tv.kb.escaped, tv.kb.escaped)

tv, ty = fresh()
ty.set_text("0123456789"); settle(ty)
check("every digit", tv.kb.field == "0123456789", repr(tv.kb.field))
tv, ty = fresh()
sym = '&#()@!?:._"/$%+[]-'
ty.set_text(sym); settle(ty)
check("every symbol on the page", tv.kb.field == sym, repr(tv.kb.field))
check("no wrong keys while typing them all", not tv.kb.escaped, tv.kb.escaped)

tv, ty = fresh()
r = ty.set_text("ab,c;d"); settle(ty)
check("characters not on the keyboard are dropped and reported", tv.kb.field == "abcd" and r["dropped"] == ",;", f"{tv.kb.field!r} {r}")

tv, ty = fresh()
ty.set_text("zzz  qq"); settle(ty)
check("double space, z/q corners", tv.kb.field == "zzz  qq", repr(tv.kb.field))

# ---- clear / submit / safety ----
tv, ty = fresh()
ty.set_text("abc9"); settle(ty)
ty.set_text(""); settle(ty)
check("empty phone box -> CLEAR button (from the symbols page)", tv.kb.field == "", repr(tv.kb.field))
ty.set_text("x7 qq"); settle(ty)
check("typing works after CLEAR (letter, digit, letters)", tv.kb.field == "x7 qq" and not tv.kb.escaped, f"{tv.kb.field!r} {tv.kb.escaped}")

for s in ["m", "mo", "mov", "movi", "movie", "movi", "movie 2", "movie 20", "movie 2024"]:
    ty.set_text(s)
settle(ty)
check("rapid typing converges on the last text", tv.kb.field == "movie 2024", repr(tv.kb.field))

ty.request_submit(); end = time.monotonic() + 10
while ty.status()["armed"] and time.monotonic() < end:
    time.sleep(0.01)
check("submit presses SEARCH (from either page)", tv.kb.submitted and tv.kb.pos == ("b", "search"), f"{tv.kb.submitted} {tv.kb.pos}")
check("typist disarms after submit", not ty.status()["armed"])
try:
    ty.set_text("x"); check("typing refused when not armed", False)
except t.NotArmed:
    check("typing refused when not armed", True)

tv2, ty2 = fresh()
ty2.note_manual_key("KEY_VOLUP"); check("volume key keeps it armed", ty2.status()["armed"])
ty2.note_manual_key("KEY_DOWN"); check("D-pad key disarms it", not ty2.status()["armed"])


class OffScreen(FakeTV):
    def app_visible(self, _):
        return False


tv3 = OffScreen(); ty3 = t.OnScreenTyper(tv3); ty3.delay = 0; ty3.arm(); ty3.set_text("abc")
time.sleep(0.4)
check("YouTube not visible -> no keys sent, disarmed", tv3.kb.keys == 0 and not ty3.status()["armed"] and "YouTube" in (ty3.status()["error"] or ""), ty3.status())

tv4, ty4 = fresh(); ty4.set_text("abc"); settle(ty4)
# highlight starts on A: A = OK (1), B = Right+OK (2), C = Right+OK (2)
check("'abc' costs the minimum 5 key presses", tv4.kb.keys == 5, tv4.kb.keys)
tv5, ty5 = fresh(); ty5.set_text("a1"); settle(ty5)
# A: OK(1); then to &123: Right x6 to N... route is planned, just check it's sane and correct
check("'a1' is typed correctly with a sensible number of presses", tv5.kb.field == "a1" and tv5.kb.keys <= 20, f"{tv5.kb.field!r} {tv5.kb.keys}")

# ---- Prime Video and Couch TV ----
for name, make in MAKE.items():
    def go():
        kb = make(); ty = t.OnScreenTyper(kb); ty.delay = 0; ty.arm(name)
        return kb, ty
    kb, ty = go()
    every = "abcdefghijklmnopqrstuvwxyz 0123456789"
    ty.set_text(every); settle(ty)
    check(f"{name}: every letter, digit and space", kb.field == every and not kb.escaped, (kb.field, kb.escaped[:3]))
    ty.set_text("avengers 2"); settle(ty); ty.set_text("avenger"); settle(ty)
    check(f"{name}: backspace uses the Delete button", kb.field == "avenger" and not kb.escaped, (kb.field, kb.escaped[:3]))
    ty.set_text(""); settle(ty); ty.set_text("9 to 5"); settle(ty)
    check(f"{name}: CLEAR, then type again", kb.field == "9 to 5" and not kb.escaped, (kb.field, kb.escaped[:3]))
    keys = kb.keys; ty.request_submit(); time.sleep(0.2)
    check(f"{name}: Enter presses nothing (results are live) and stays ready", kb.keys == keys and ty.status()["armed"], (kb.keys - keys, ty.status()))
    r = ty.set_text("a-b!"); settle(ty)
    check(f"{name}: symbols it doesn't have are reported", kb.field == "ab" and r["dropped"] == "!-", (kb.field, r["dropped"]))
    ty.note_manual_key("KEY_RIGHT")
    check(f"{name}: manual D-pad stops it and names the start key", not ty.status()["armed"] and (" on %s," % ("a" if name == "Prime Video" else "q")) in ty.status()["error"], ty.status())

# ---- Hotstar: two pages with gaps; positions measured from photos of the TV ----
def hot():
    kb = HotstarKeyboard(); ty = t.OnScreenTyper(kb); ty.delay = 0; ty.arm("Hotstar")
    return kb, ty


kb, ty = hot()
every = "abcdefghijklmnopqrstuvwxyz 0123456789"
ty.set_text(every); settle(ty)
check("Hotstar: every letter, space and digit (both pages)", kb.field == every and not kb.escaped, (kb.field, kb.escaped[:3]))
ty.set_text("a1 b2 c3 z9"); settle(ty)
check("Hotstar: switching pages back and forth", kb.field == "a1 b2 c3 z9" and not kb.escaped, (kb.field, kb.escaped[:3]))
ty.set_text("a1 b2"); settle(ty)
check("Hotstar: backspace across pages", kb.field == "a1 b2" and not kb.escaped, (kb.field, kb.escaped[:3]))
ty.set_text(""); settle(ty)
check("Hotstar: emptying the box deletes one by one (no Clear key)", kb.field == "" and not kb.escaped, (kb.field, kb.escaped[:3]))
ty.set_text("hi 90"); settle(ty)
check("Hotstar: typing again afterwards", kb.field == "hi 90" and not kb.escaped, (kb.field, kb.escaped[:3]))

# ---- Netflix: SPACE and DELETE above a 6x6 grid ----
nk = NetflixKeyboard(); ty = t.OnScreenTyper(nk); ty.delay = 0; ty.arm("Netflix")
every = "abcdefghijklmnopqrstuvwxyz 0123456789"
ty.set_text(every); settle(ty)
check("Netflix: every letter, space and digit", nk.field == every and not nk.escaped, (nk.field, nk.escaped[:3]))
ty.set_text("the crown 2"); settle(ty); ty.set_text("the crown"); settle(ty)
check("Netflix: edit and backspace", nk.field == "the crown" and not nk.escaped, (nk.field, nk.escaped[:3]))
ty.set_text(""); settle(ty); ty.set_text("f1 d"); settle(ty)
check("Netflix: empty (no Clear key), then type again", nk.field == "f1 d" and not nk.escaped, (nk.field, nk.escaped[:3]))

sys.exit(1 if check.failed else 0)
