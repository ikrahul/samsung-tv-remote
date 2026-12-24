"""A fake Samsung TV for testing pairing behaviour: HTTP :8001 + websocket-over-TLS :8002 on 127.0.0.1.

It counts the "Allow" popups a real TV would show. Control it over http://127.0.0.1:8001/ctl?...
  mode=ignore      popup is never answered (times out after 25s)
  mode=allow&after=N   the person presses Allow N seconds after the popup appears
  mode=deny&deny=S the person presses Deny after S seconds (default 4; 0 = the TV itself says no at once)
Real-life trouble, for reliability tests (the TV pings every `ping` seconds and drops a client that misses two, as the real one does):
  hello=S          a known phone gets its hello only after S seconds
  flaky=N&how=X    the next N requests from a KNOWN phone get X instead: timeOut | unauthorized | close
  kick=1           drop every open connection       mute=1/0   go silent on open connections (link lost, no goodbye)
  net=off/on       TV off the network / back        rest=slow/ok   the info page stops answering in time
  strict=1         a key only works from the address it was handed out to, as on the real TV (own=IP: GOODTOKEN belongs to IP)
  how=hang         (with flaky=N) takes the call, then says nothing and answers no pings
  wol=1            a TV that is off comes back on after a wake-up signal (UDP port 9)
If the client hangs up before the person presses Allow, the approval goes nowhere (like the real TV).
"""
import base64, hashlib, json, os, select, socket, ssl, struct, sys, threading, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

HERE = os.environ.get("FAKETV_CERTS") or os.path.dirname(os.path.abspath(__file__))
CLIENTS = []
STATE = {"strict": False, "owner": {}, "volume": 37, "muted": False, "deny": 4.0, "wol": 0, "wol_seen": 0, "goodbyes": 0, "hello": 0.3, "flaky": 0, "how": "close", "mute": False, "net": True, "rest": "ok", "ping": 10.0, "couch": False, "app": "none", "log": [], "mode": "ignore", "after": 1.0, "power": "on", "popups": 0, "connections": 0, "keys": 0, "valid": {"GOODTOKEN"}}
LOCK = threading.Lock()


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def send(sock, obj):
    p = json.dumps(obj).encode()
    h = bytes([0x81, len(p)]) if len(p) < 126 else bytes([0x81, 126]) + struct.pack(">H", len(p))
    sock.sendall(h + p)


def read_exact(sock, n):
    b = b""
    while len(b) < n:
        c = sock.recv(n - len(b))
        if not c:
            raise ConnectionError("client closed")
        b += c
    return b


def read_frame(sock):
    b0, b1 = read_exact(sock, 2)
    n = b1 & 0x7F
    if n == 126:
        n = struct.unpack(">H", read_exact(sock, 2))[0]
    mask = read_exact(sock, 4) if b1 & 0x80 else b"\0\0\0\0"
    data = bytes(c ^ mask[i % 4] for i, c in enumerate(read_exact(sock, n)))
    return b0 & 0x0F, data


def hung_up(sock, seconds):
    """Wait `seconds`; return True if the client closed the connection meanwhile."""
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if sock.pending() or select.select([sock], [], [], 0.2)[0]:
            try:
                op, data = read_frame(sock)
                if op == 8:
                    return True
                if op == 9:                    # a TV showing a popup still answers pings
                    sock.sendall(bytes([0x8A, len(data)]) + data)
            except (ConnectionError, OSError, ssl.SSLError):
                return True
    return False


def client(sock, who="127.0.0.1"):
    try:
        req = b""
        while b"\r\n\r\n" not in req:
            c = sock.recv(4096)
            if not c:
                return
            req += c
        lines = req.decode("latin1").split("\r\n")
        q = parse_qs(urlparse(lines[0].split()[1]).query)
        token = q.get("token", [None])[0]
        key = next(l.split(":", 1)[1].strip() for l in lines if l.lower().startswith("sec-websocket-key"))
        accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        sock.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                      f"Sec-WebSocket-Accept: {accept}\r\n\r\n").encode())
        cid = str(uuid.uuid4())
        CLIENTS.append(sock)
        with LOCK:
            STATE["connections"] += 1
            known = token in STATE["valid"] and STATE["owner"].get(token, who) == who
            mode, after = STATE["mode"], STATE["after"]
        if known:
            with LOCK:
                trick = STATE["how"] if STATE["flaky"] > 0 else None
                STATE["flaky"] = max(0, STATE["flaky"] - 1)
            if trick == "hang":
                while sock.recv(4096):
                    pass
                return
            if trick:
                time.sleep(0.2)
                if trick != "close":
                    send(sock, {"event": "ms.channel." + trick})
                return
            time.sleep(STATE["hello"])
            send(sock, {"event": "ms.channel.connect", "data": {"id": cid, "clients": [{"id": cid, "attributes": {"token": token}}]}})
        else:
            with LOCK:
                STATE["popups"] += 1
                n = STATE["popups"]
            log(f"POPUP #{n} (token={'none' if token is None else 'unknown'})")
            if mode == "deny":
                time.sleep(STATE["deny"])
                send(sock, {"event": "ms.channel.unauthorized"})
                return
            if mode == "ignore":
                if not hung_up(sock, 25):
                    send(sock, {"event": "ms.channel.timeOut"})
                log(f"popup #{n} ended unanswered")
                return
            if hung_up(sock, after):
                log(f"popup #{n}: Allow pressed too late - the app had already hung up")
                return
            new = uuid.uuid4().hex[:8]
            with LOCK:
                STATE["valid"].add(new)
                if STATE["strict"]:
                    STATE["owner"][new] = who
            log(f"popup #{n}: ALLOWED, issued a new token")
            send(sock, {"event": "ms.channel.connect", "data": {"id": cid, "token": new, "clients": []}})
        seen = [time.monotonic()]

        def keepalive():                     # as measured on the real TV: ping, and drop after two unanswered
            while True:
                time.sleep(STATE["ping"])
                if STATE["mute"]:
                    continue
                try:
                    if time.monotonic() - seen[0] > STATE["ping"] * 1.9:
                        sock.sendall(bytes([0x88, 8]) + b"\x03\xednotack")
                        sock.close()
                        return
                    sock.sendall(bytes([0x89, 1, 0]))
                except (OSError, ValueError):
                    return
        threading.Thread(target=keepalive, daemon=True).start()
        while True:
            op, data = read_frame(sock)
            if STATE["mute"]:
                continue
            seen[0] = time.monotonic()
            if op == 9:
                sock.sendall(bytes([0x8A, len(data)]) + data)
            if op == 8:
                with LOCK:
                    STATE["goodbyes"] += 1
                return
            if op == 1:
                p = json.loads(data).get("params", {})
                with LOCK:
                    if p.get("TypeOfRemote") == "SendRemoteKey":
                        STATE["keys"] += 1
                        STATE["log"].append(p["DataOfCmd"])
                        k = p["DataOfCmd"]
                        STATE["volume"] = min(100, max(0, STATE["volume"] + {"KEY_VOLUP": 1, "KEY_VOLDOWN": -1}.get(k, 0)))
                        STATE["muted"] ^= k == "KEY_MUTE"
                    elif p.get("TypeOfRemote") == "SendInputString":
                        STATE["log"].append("TEXT:" + base64.b64decode(p["Cmd"]).decode())
    except (ConnectionError, OSError, ssl.SSLError, StopIteration):
        pass
    finally:
        sock.close()


class Renderer(BaseHTTPRequestHandler):
    """The TV's volume service (UPnP), port 9197."""
    def log_message(self, *a):
        pass

    def do_POST(self):
        what = "Mute" if b"GetMute" in self.rfile.read(int(self.headers["Content-Length"])) else "Volume"
        out = f"<x><Current{what}>{int(STATE['muted']) if what == 'Mute' else STATE['volume']}</Current{what}></x>".encode()
        self.send_response(200 if STATE["net"] else 500)
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)


class Http(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        u = urlparse(self.path)
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        if u.path == "/ctl":
            with LOCK:
                if "mode" in q:
                    STATE["mode"] = q["mode"]
                if "after" in q:
                    STATE["after"] = float(q["after"])
                if "power" in q:
                    STATE["power"] = q["power"]
                if "reset" in q:
                    STATE.update(popups=0, connections=0, keys=0, goodbyes=0, log=[])
                for k in ("hello", "ping", "deny"):
                    if k in q:
                        STATE[k] = float(q[k])
                if "flaky" in q:
                    STATE["flaky"], STATE["how"] = int(q["flaky"]), q.get("how", "close")
                if "wol" in q:
                    STATE["wol"], STATE["wol_seen"] = int(q["wol"]), 0
                if "mute" in q:
                    STATE["mute"] = q["mute"] == "1"
                if "rest" in q:
                    STATE["rest"] = q["rest"]
                if "net" in q:
                    STATE["net"] = q["net"] == "on"
                if q.get("kick") or q.get("net") == "off":
                    for c in list(CLIENTS):
                        try:
                            c.shutdown(socket.SHUT_RDWR)
                        except OSError:
                            pass
                    CLIENTS.clear()
                if "couch" in q:        # Couch TV running (the real TV never reports it as visible)
                    STATE["couch"] = q["couch"] == "1"
                if "app" in q:          # which app id is on screen ("none" = home screen)
                    STATE["app"] = q["app"]
                if "ime" in q:          # the TV's own keyboard opens / closes
                    for c in list(CLIENTS):
                        try:
                            send(c, {"event": "ms.remote.imeStart" if q["ime"] == "start" else "ms.remote.imeEnd"})
                        except OSError:
                            CLIENTS.remove(c)
                if "forget" in q:
                    STATE["valid"], STATE["owner"] = {"GOODTOKEN"}, {}
                if "strict" in q:
                    STATE["strict"] = q["strict"] == "1"
                if "own" in q:
                    STATE["owner"]["GOODTOKEN"] = q["own"]
                body = {k: STATE[k] for k in ("mode", "popups", "connections", "keys", "goodbyes", "wol_seen")}
                if "log" in q:
                    body["log"] = list(STATE["log"])
        elif not STATE["net"]:
            self.connection.close()
            return
        elif STATE["rest"] == "slow":
            time.sleep(6)
            return
        elif u.path == "/api/v2/":
            body = {"name": os.environ.get("FAKETV_NAME", "Fake TV"), "device": {"modelName": os.environ.get("FAKETV_MODEL", "FAKE"), "udn": "uuid:fake", "PowerState": STATE["power"],
                                                  "wifiMac": "00:00:00:00:00:00"}}
        else:
            app_id = u.path.rsplit("/", 1)[-1]
            body = ({"visible": False, "running": STATE["couch"]} if app_id.startswith("CouchTV")
                    else {"visible": app_id == STATE["app"], "running": app_id == STATE["app"]})
        out = json.dumps(body).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)


def main():
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(os.path.join(HERE, "cert.pem"), os.path.join(HERE, "key.pem"))
    ls = socket.socket()
    ls.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    ls.bind(("127.0.0.1", 8002))
    ls.listen(32)
    threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", 8001), Http).serve_forever, daemon=True).start()
    threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", 9197), Renderer).serve_forever, daemon=True).start()
    log("fake TV up")

    def wake():
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        u.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            u.bind(("0.0.0.0", 9))
        except OSError:
            return
        while True:
            pkt, _ = u.recvfrom(256)
            if pkt[:6] == b"\xff" * 6 and pkt[6:12] == b"\0\0\0\0\0\1":      # only this fake TV's address
                STATE["wol_seen"] += 1
                if STATE["wol"]:
                    STATE["net"], STATE["power"] = True, "on"
    threading.Thread(target=wake, daemon=True).start()
    while True:
        raw, peer = ls.accept()
        if not STATE["net"]:
            raw.close()
            continue
        try:
            s = ctx.wrap_socket(raw, server_side=True)
        except (ssl.SSLError, OSError):
            continue
        threading.Thread(target=client, args=(s, peer[0]), daemon=True).start()


if __name__ == "__main__":
    main()
