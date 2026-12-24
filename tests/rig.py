"""What the tests share: a fake TV, the app's core on an ordinary Java, the web server, and a browser.

Nothing here ever talks to a real TV. Needs Python 3.9+, a JDK (11+), openssl, and the local ports 8001, 8002, 8767 and 9197.
The page tests also need Playwright (`pip install playwright && playwright install chromium`); CHROME=/path uses another browser.
"""
import atexit, base64, glob, json, os, subprocess, sys, tempfile, time, urllib.error, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
UI = os.path.join(ROOT, "ui")
BUILD = os.path.join(HERE, ".build")                      # compiled classes, downloaded jar, screenshots; not in git
SHOTS = os.path.join(BUILD, "shots")
TMP = tempfile.mkdtemp(prefix="tvremote-test-")
CFG = os.path.join(TMP, "config.json")                    # the settings of the app under test
APP = "http://127.0.0.1:8767"
ORG_JSON = "https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar"      # Android has it built in
failed = []
_running = []
atexit.register(lambda: [p.kill() for p in _running if p.poll() is None])


def check(name, ok, detail=""):
    print(("  PASS  " if ok else "  FAIL  ") + name + ("" if ok else f"\n          got: {detail}"), flush=True)
    if not ok:
        failed.append(name)


def finish():
    print("\n" + ("ALL PASSED" if not failed else f"{len(failed)} FAILED"))
    sys.exit(1 if failed else 0)


def get(url, data=None, timeout=200):
    req = urllib.request.Request(url, data=None if data is None else json.dumps(data).encode(),
                                 headers={"Content-Type": "application/json", "X-Remote": "1"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        return json.load(e)


def api(path, data=None, timeout=200):
    return get(APP + path, data, timeout)


def tv(**q):
    """Tell the fake TV something (see faketv.py) and read its counters."""
    return get("http://127.0.0.1:8001/ctl?log=1&" + "&".join(f"{k}={v}" for k, v in q.items()))


def wait_for(url, process=None, seconds=30):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            urllib.request.urlopen(url, timeout=2).read()
            return
        except OSError:
            if process and process.poll() is not None:
                break
            time.sleep(0.05)
    raise SystemExit(f"nothing answers at {url}")


def start_fake_tv():
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", f"{TMP}/key.pem", "-out", f"{TMP}/cert.pem",
                    "-days", "2", "-subj", "/CN=faketv"], check=True, capture_output=True)
    p = subprocess.Popen([sys.executable, "-B", os.path.join(HERE, "faketv.py")], env={**os.environ, "FAKETV_CERTS": TMP}, stdout=subprocess.DEVNULL)
    _running.append(p)
    wait_for("http://127.0.0.1:8001/ctl", p)
    return p


def classpath():
    """Compiles the app's core, the harness and the Java tests; returns the class path to run them with."""
    jar, out = os.environ.get("ORG_JSON") or os.path.join(BUILD, "json.jar"), os.path.join(BUILD, "classes")
    os.makedirs(out, exist_ok=True)
    if not os.path.exists(jar):
        urllib.request.urlretrieve(ORG_JSON, jar)
    subprocess.run(["javac", "--release", "11", "-Xlint:-options", "-cp", jar, "-d", out,
                    *glob.glob(os.path.join(ROOT, "android/src/app/tvremote/core/*.java")), *glob.glob(os.path.join(HERE, "*.java"))], check=True)
    return out + os.pathsep + jar


def java_client(*more):
    """The app: its real core and page, with a small web server in place of Android."""
    return ["java", "-cp", classpath(), "Harness", CFG, UI, "8767", *more]


def python_client():
    code = ("import sys, pathlib; sys.path.insert(0, %r); import tvremote as t; from http.server import ThreadingHTTPServer; "
            "t.CONFIG_PATH = pathlib.Path(%r); ThreadingHTTPServer(('127.0.0.1', 8767), t.make_handler(t.TV(t.load_config()), True)).serve_forever()")
    return [sys.executable, "-B", "-c", code % (os.path.join(ROOT, "server"), CFG)]


def start(client, **env):
    # TVREMOTE_NO_DISCOVERY: never go looking for real TVs on the network this test runs in
    p = subprocess.Popen(client, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env={**os.environ, "TVREMOTE_NO_DISCOVERY": "1", **env})
    _running.append(p)
    wait_for(APP + "/", p)
    return p


def settings(token="GOODTOKEN", accepted=True, **more):
    json.dump({"ip": "127.0.0.1", "udn": "uuid:fake", "mac": "00:00:00:00:00:01", "token": token, **({"accepted": token} if accepted else {}), **more}, open(CFG, "w"))


def browser(playwright):
    os.makedirs(SHOTS, exist_ok=True)
    return playwright.chromium.launch(executable_path=os.environ.get("CHROME") or None, args=["--no-sandbox", "--disable-gpu"])


def phone_font():
    """Screenshots look like on a Samsung phone if its font file is given: UI_FONT=/path/to.ttf. Returns CSS or ''."""
    f = os.environ.get("UI_FONT")
    return "@font-face{font-family:sec;font-weight:100 900;src:url(data:font/ttf;base64," + base64.b64encode(open(f, "rb").read()).decode() + ")}" if f else ""
