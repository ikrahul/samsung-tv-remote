#!/usr/bin/env python3
"""Refuses to let private data out: looks for your own TV's details and for keys in everything git would publish, and in an APK.

    python3 tools/check_private.py [some.apk]

What counts as yours is read from the config files the web server keeps (never in git). Prints where, never what.
"""
import json, os, re, subprocess, sys, zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
mine = {}
for path in ("server/config.json", "config.json"):
    f = os.path.join(ROOT, path)
    if os.path.exists(f):
        c = json.load(open(f))
        mine.update({f"your TV's {k}": str(c[k]).lower().encode() for k in ("token", "udn", "mac") if c.get(k)})
        mine.update({"a pairing key": str(k["token"]).lower().encode() for k in c.get("keys", []) if k.get("token")})
PATTERNS = {"a private key": rb"-----BEGIN [A-Z ]*PRIVATE KEY", "a GitHub token": rb"\b(gh[pousr]_|github_pat_)[A-Za-z0-9_]{20,}",
            "an e-mail address": rb"[\w.+-]+@(?!users\.noreply\.github\.com)[\w-]+\.(com|org|net|dev|in|io)\b"}
NEVER = re.compile(r"(^|/)(config\.json|keystore\.pass|tv_defaults\.json|tools\.env)$|\.(keystore|jks|apk)$|^android/signing/")
bad = []


def look(name, data):
    low = data.lower()
    bad.extend(f"{name}: {what}" for what, v in mine.items() if v in low)
    bad.extend(f"{name}: {what}" for what, p in PATTERNS.items() if re.search(p, data))
    if NEVER.search(name.split("!")[-1]):
        bad.append(f"{name}: a file that must stay private")


files = subprocess.run(["git", "-C", ROOT, "ls-files", "-z", "--cached", "--others", "--exclude-standard"], capture_output=True, check=True).stdout.decode().split("\0")
for f in filter(None, files):
    if os.path.isfile(os.path.join(ROOT, f)):
        look(f, open(os.path.join(ROOT, f), "rb").read())
for apk in sys.argv[1:]:
    with zipfile.ZipFile(apk) as z:
        for n in z.namelist():
            look(f"{os.path.basename(apk)}!{n}", z.read(n))
print("\n".join(bad) if bad else f"nothing private in {len(files) - 1} files" + (" and the APK" if sys.argv[1:] else ""))
sys.exit(1 if bad else 0)
