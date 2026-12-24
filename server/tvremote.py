#!/usr/bin/env python3
"""
tvremote - a zero-dependency web remote for Samsung Tizen TVs.

    python3 tvremote.py              start the web remote (http://localhost:8765)
    python3 tvremote.py --lan        ...and let other devices on the Wi-Fi use it too
    python3 tvremote.py pair         pair with the TV (accept the prompt on the TV)
    python3 tvremote.py key KEY_MUTE send one key from the command line
    python3 tvremote.py text "hello" type into a text field that's open on the TV
    python3 tvremote.py discover     list Samsung TVs found on the network

Talks to the TV over Samsung's remote-control WebSocket API (wss://<tv>:8002).
Only the Python standard library is used.
"""
import argparse
import base64
import hashlib
import json
import os
import queue
import re
import socket
import ssl
import struct
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
CONFIG_PATH = HERE / "config.json"
UI = HERE.parent / "ui"             # the page, shared with the Android app
UI_TYPES = {".html": "text/html; charset=utf-8", ".css": "text/css; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".webp": "image/webp"}
APP_NAME = "Phone Remote"  # how this remote shows up in the TV's device list
DEFAULT_PORT = 8765

# Fallback shortcuts if the TV won't list its installed apps. Only the ones the
# TV actually has installed are shown (checked over the TV's REST API).
KNOWN_APPS = {
    "Netflix": "3201907018807",
    "YouTube": "111299001912",
    "Prime Video": "3201910019365",
    "Apple TV": "3201807016597",
    "Disney+": "3201901017640",
    "Spotify": "3201606009684",
    "Couch TV": "CouchTV001.CouchTV",
}
COUCH_ID = KNOWN_APPS["Couch TV"]
HOTSTAR_ID = "hotstar-unlisted"   # its real app id is unknown, so the TV can't be asked about it

MAX_TEXT = 500
# Opt-in: keeps the TV's raw messages in memory and serves them at /api/events. Off by default
# because they can contain whatever is in a text field (including passwords).
DEBUG = os.environ.get("TVREMOTE_DEBUG") == "1"
KEY_RE = re.compile(r"^KEY_[A-Z0-9_]{1,32}$")
APP_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
HOST_RE = re.compile(r"^(localhost|\d{1,3}(\.\d{1,3}){3}|\[[0-9a-fA-F:]+\])(:\d+)?$")


# --------------------------------------------------------------------------- #
# config
# --------------------------------------------------------------------------- #
def load_config():
    try:
        return json.loads(CONFIG_PATH.read_text())
    except FileNotFoundError:
        return {}
    except json.JSONDecodeError:
        sys.exit(f"{CONFIG_PATH} is not valid JSON - fix or delete it.")


def save_config(cfg):
    tmp = CONFIG_PATH.with_suffix(".tmp")
    tmp.write_text(json.dumps(cfg, indent=2) + "\n")
    os.chmod(tmp, 0o600)  # holds the TV pairing token
    os.replace(tmp, CONFIG_PATH)


# --------------------------------------------------------------------------- #
# minimal RFC 6455 websocket client (the TV's API is a websocket)
# --------------------------------------------------------------------------- #
class WS:
    def __init__(self, sock, leftover=b""):
        self.sock = sock
        self.buf = leftover
        self._send_lock = threading.Lock()
        self.heard = time.monotonic()    # when the TV last said anything at all
        self._ping_no = 0
        self._pong = threading.Condition()
        self._pong_no = 0

    @classmethod
    def connect(cls, host, port, path, secure, timeout=5):
        raw = socket.create_connection((host, port), timeout=timeout)
        if secure:
            # The TV uses a self-signed certificate, so it can't be verified
            # against a CA. We only ever connect to the LAN address you configured.
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            raw = ctx.wrap_socket(raw, server_hostname=host)
        key = base64.b64encode(os.urandom(16)).decode()
        raw.sendall(
            (
                f"GET {path} HTTP/1.1\r\nHost: {host}:{port}\r\n"
                f"Upgrade: websocket\r\nConnection: Upgrade\r\n"
                f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
            ).encode()
        )
        data = b""
        while b"\r\n\r\n" not in data:
            chunk = raw.recv(4096)
            if not chunk:
                raise ConnectionError("TV closed the connection during handshake")
            data += chunk
            if len(data) > 65536:
                raise ConnectionError("oversized handshake response")
        head, _, rest = data.partition(b"\r\n\r\n")
        lines = head.decode("latin1").split("\r\n")
        if len(lines[0].split()) < 2 or lines[0].split()[1] != "101":
            raise ConnectionError(f"websocket upgrade refused: {lines[0]}")
        headers = {k.strip().lower(): v.strip() for k, v in (l.split(":", 1) for l in lines[1:] if ":" in l)}
        want = base64.b64encode(
            hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
        ).decode()
        if headers.get("sec-websocket-accept") != want:
            raise ConnectionError("bad Sec-WebSocket-Accept from TV")
        return cls(raw, rest)

    def _need(self, n):
        # Buffer is only consumed once a whole frame is present, so a socket
        # timeout here never leaves a half-read frame behind.
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("TV closed the connection")
            self.buf += chunk

    def _frame(self):
        self._need(2)
        b0, b1 = self.buf[0], self.buf[1]
        fin, op = b0 >> 7, b0 & 0x0F
        masked, ln, off = b1 >> 7, b1 & 0x7F, 2
        if ln == 126:
            self._need(4)
            ln, off = struct.unpack(">H", self.buf[2:4])[0], 4
        elif ln == 127:
            self._need(10)
            ln, off = struct.unpack(">Q", self.buf[2:10])[0], 10
        mask = b""
        if masked:
            self._need(off + 4)
            mask, off = self.buf[off : off + 4], off + 4
        self._need(off + ln)
        payload = self.buf[off : off + ln]
        if masked:
            payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.buf = self.buf[off + ln :]
        return fin, op, payload

    def recv(self):
        """Next complete text message. Raises socket.timeout if none is ready yet."""
        parts = []
        while True:
            fin, op, payload = self._frame()
            self.heard = time.monotonic()
            if op == 0x9:  # ping
                self._send_frame(0xA, payload)
            elif op == 0xA:  # pong
                with self._pong:
                    if len(payload) == 8:
                        self._pong_no = struct.unpack(">Q", payload)[0]
                    self._pong.notify_all()
            elif op == 0x8:  # close
                raise ConnectionError("TV closed the connection")
            elif op in (0x1, 0x2, 0x0):
                parts.append(payload)
                if fin:
                    return b"".join(parts).decode("utf-8", "replace")

    def _send_frame(self, opcode, payload=b""):
        n = len(payload)
        if n < 126:
            header = bytes([0x80 | opcode, 0x80 | n])
        elif n < 65536:
            header = bytes([0x80 | opcode, 0x80 | 126]) + struct.pack(">H", n)
        else:
            header = bytes([0x80 | opcode, 0x80 | 127]) + struct.pack(">Q", n)
        mask = os.urandom(4)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        with self._send_lock:
            self.sock.sendall(header + mask + masked)

    def send(self, text):
        self._send_frame(0x1, text.encode())

    def alive(self, wait=0.7):
        """Is the TV really still there? A dead link accepts writes happily, so ask and wait for the echo."""
        with self._pong:
            self._ping_no += 1
            mine = self._ping_no
        try:
            self._send_frame(0x9, struct.pack(">Q", mine))
        except OSError:
            return False
        with self._pong:
            return self._pong.wait_for(lambda: self._pong_no >= mine, wait)

    def close(self):
        try:
            self._send_frame(0x8, b"")
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass


# --------------------------------------------------------------------------- #
# network helpers
# --------------------------------------------------------------------------- #
def http_json(url, method="GET", timeout=2.0):
    req = urllib.request.Request(url, method=method, data=b"" if method == "POST" else None)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        body = r.read()
    return json.loads(body) if body else {}


def ssdp_find_samsung(wait=3.0):
    """Return IPs of Samsung devices that answer an SSDP search."""
    msg = "\r\n".join(
        ["M-SEARCH * HTTP/1.1", "HOST: 239.255.255.250:1900", 'MAN: "ssdp:discover"', "MX: 2",
         "ST: urn:dial-multiscreen-org:service:dial:1", "", ""]
    ).encode()
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
    s.settimeout(0.5)
    found = []
    try:
        for _ in range(2):
            s.sendto(msg, ("239.255.255.250", 1900))
        end = time.time() + wait
        while time.time() < end:
            try:
                data, addr = s.recvfrom(65535)
            except socket.timeout:
                continue
            if b"samsung" in data.lower() and addr[0] not in found:
                found.append(addr[0])
    finally:
        s.close()
    return found


def describe(ip, timeout=2.0):
    """TV's own device-info endpoint -> flat dict, or None if it doesn't answer."""
    try:
        d = http_json(f"http://{ip}:8001/api/v2/", timeout=timeout)
    except (OSError, ValueError):
        return None
    dev = d.get("device", {})
    return {
        "ip": ip,
        "name": d.get("name") or dev.get("name"),
        "model": dev.get("modelName"),
        "udn": dev.get("udn") or d.get("id"),
        "mac": dev.get("wifiMac"),
        "power": (dev.get("PowerState") or "on").lower(),
    }


def discover(wait=3.0):
    tvs = []
    for ip in ssdp_find_samsung(wait):
        info = describe(ip)
        if info:
            tvs.append(info)
    return tvs


def wake_on_lan(mac, ip=None):
    raw = bytes.fromhex(re.sub(r"[^0-9a-fA-F]", "", mac))
    if len(raw) != 6:
        raise ValueError(f"bad MAC address: {mac}")
    packet = b"\xff" * 6 + raw * 16
    targets = ["255.255.255.255"]
    if ip and re.fullmatch(r"\d+\.\d+\.\d+\.\d+", ip):
        targets.append(ip.rsplit(".", 1)[0] + ".255")
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    try:
        for t in targets:
            for port in (9, 7):
                s.sendto(packet, (t, port))
    finally:
        s.close()


# --------------------------------------------------------------------------- #
# the TV
# --------------------------------------------------------------------------- #
class TVError(Exception):
    """Generic failure; .needs_pairing tells the UI to offer the Pair button."""

    needs_pairing = False


class NotPaired(TVError):
    needs_pairing = True


class Unreachable(TVError):
    """Nothing answers at the TV's address: no point in retrying right away."""


# Pairing must be "Allow once, never again". A request that needs approval puts a popup on the TV, so:
# only ONE request is ever open; it stays open until the person answers (so Allow always lands and the
# token is saved); and if the TV doesn't allow us we never ask again by ourselves - only Pair does.
# A token the TV has accepted before ("accepted" in config.json) is trusted: trouble with it is a connection
# problem to retry, not a pairing problem - unless the TV keeps saying no, or says it after a popup had time to be seen.
QUICK_S = 6.0        # new token: silence longer than this means the popup is on screen
QUICK_TRUSTED_S = 15.0   # trusted token: a busy or starting TV can take this long
SILENT_TRUSTED_S = 40.0  # trusted token, no answer at all: start over
POPUP_S = 10.0       # a "no" later than this means a popup was on screen
STRIKES_TRUSTED, STRIKES_NEW = 6, 2      # quick "no"s in a row that count as a real no
APPROVE_S = 120.0    # how long one request waits for the person
NOT_ALLOWED = "The TV isn't accepting this remote. Tap Pair, then choose Allow on the TV."


class TV:
    def __init__(self, cfg):
        self.cfg = cfg
        self.ws = None
        self.lock = threading.RLock()
        self._lane = threading.Lock()
        self._waiters = {}
        self._last_rediscover = 0.0
        self.conn = threading.Condition(threading.RLock())  # guards the fields below
        self._connecting = False
        self._asked_at = 0.0             # when the current request reached the TV (0 = not yet)
        self._refused = None             # set when the TV didn't allow us: no automatic retries
        self._pair_token_failed = False
        self._refused_at = None          # the address we had then: on another network the answer may differ
        self._connect_error = None       # last network-type failure
        self._retry_not_before = 0.0
        self._tries = self._strikes = self._silent = 0   # failures in a row: of any kind / quick "no"s / long silences
        self._patient = False            # the person is dealing with a popup: never cut the request short
        self.ime = False  # True while the TV is showing its on-screen keyboard
        self._apps_cache = None   # (time, list)
        self._ws_apps_ok = None   # None = not tried yet, False = this TV doesn't answer the installed-apps query
        self._live_app = None     # name of the known app on screen, as last seen
        self.events = deque(maxlen=80)  # recent raw TV events (only filled when TVREMOTE_DEBUG=1)
        self.typer = OnScreenTyper(self)  # types into apps that draw their own keyboard (YouTube)

    # ---- address handling -------------------------------------------------
    def info(self):
        """Device info if the TV answers on its current IP, else try to find it again."""
        ip = self.cfg.get("ip")
        info = describe(ip, timeout=1.5) if ip else None
        if info:
            return info
        # IP may have changed (DHCP). Look for the same TV, at most once a minute.
        if time.time() - self._last_rediscover > 60:
            self._last_rediscover = time.time()
            for cand in discover(2.5):
                same = self.cfg.get("udn") and cand["udn"] == self.cfg["udn"]
                only = not self.cfg.get("udn") and not ip
                if same or only:
                    self._adopt(cand)
                    return cand
        return None

    def set_ip(self, ip):
        """Point the remote at a different address (settings screen). The pairing token is kept."""
        if not re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", ip) or any(int(x) > 255 for x in ip.split(".")):
            raise TVError("That doesn't look like an IP address, e.g. 192.168.1.2")
        info = describe(ip, timeout=2.5)
        if not info:
            raise TVError(f"Nothing answered at {ip}. Is the TV on and on this Wi-Fi?")
        with self.lock:
            self._drop()
            self._apps_cache = None
            self.cfg.update({k: info[k] for k in ("ip", "udn", "mac") if info.get(k)})
            self.cfg["name"] = info.get("name") or self.cfg.get("name")
            save_config(self.cfg)
        return {}

    def _adopt(self, info):
        with self.lock:
            changed = info["ip"] != self.cfg.get("ip")
            self.cfg.update({k: info[k] for k in ("ip", "udn", "mac") if info.get(k)})
            self.cfg["name"] = info.get("name") or self.cfg.get("name")
            save_config(self.cfg)
            if changed:
                self._drop()

    # ---- websocket session ------------------------------------------------
    def _drop(self):
        ws, self.ws = self.ws, None
        self.ime = False
        if ws:
            ws.close()

    # The TV ties a token to the phone's (or computer's) network identity: on another Wi-Fi the same phone has another
    # hardware address and is a stranger. So one token is kept per address: cfg["keys"] = [{"ip", "token"}], newest first.
    def _here(self):
        """This device's address as the TV sees it."""
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect((self.cfg["ip"], 9))
            return s.getsockname()[0]
        except (OSError, KeyError):
            return None
        finally:
            s.close()

    def _key(self):
        """(token for this network, whether the TV has accepted it here)."""
        last, keys, here = self.cfg.get("token"), self.cfg.get("keys") or [], self._here()
        for k in keys:
            if here and k.get("ip") == here and k.get("token"):
                return k["token"], True
        return last, bool(last) and not keys and last == self.cfg.get("accepted")

    def _remember_key(self, token):
        here = self._here()
        keys = [{"ip": here, "token": token}] + [k for k in self.cfg.get("keys") or [] if k.get("ip") != here and k.get("token") != token]
        if keys[:8] != self.cfg.get("keys") or token != self.cfg.get("token") or token != self.cfg.get("accepted"):
            self.cfg.update(keys=keys[:8], token=token, accepted=token)
            save_config(self.cfg)  # on disk before anything else happens

    def _trusted(self):
        return self._key()[1]

    def _quick(self):
        return QUICK_TRUSTED_S if self._trusted() else QUICK_S

    def _open(self, use_token):
        """One connection request. Only ever runs on the single connector thread (see _start_connect)."""
        ip = self.cfg.get("ip")
        if not ip:
            raise TVError("No TV configured yet.")
        token, trusted = self._key() if use_token else (None, False)
        name = base64.b64encode(APP_NAME.encode()).decode()
        path = f"/api/v2/channels/samsung.remote.control?name={name}"
        if token:
            path += f"&token={token}"
        try:
            ws = WS.connect(ip, 8002, path, secure=True, timeout=5)
        except (OSError, ConnectionError) as e:
            raise Unreachable("The TV doesn't answer. It may be off: tap Power to wake it.") from e
        asked = time.time()
        with self.conn:
            self._asked_at = asked
        try:
            while True:
                # Never give up early: hanging up while the popup is on screen would throw away
                # the person's "Allow" and the token that comes with it.
                limit = SILENT_TRUSTED_S if trusted and not self._patient else APPROVE_S
                left = asked + limit - time.time()
                if left <= 0:
                    raise self._unanswered(ip)
                ws.sock.settimeout(min(left, 1.0))
                try:
                    msg = json.loads(ws.recv())
                except socket.timeout:
                    continue
                ev = msg.get("event")
                if ev == "ms.channel.connect":
                    good = str((msg.get("data") or {}).get("token") or token or "")
                    if good:
                        self._remember_key(good)
                    break
                if ev in ("ms.channel.unauthorized", "ms.channel.timeOut"):
                    took = time.time() - asked
                    self._strikes += 1
                    if (took >= POPUP_S or (took >= 3 and ev.endswith("unauthorized"))
                            or self._strikes >= (STRIKES_TRUSTED if trusted else STRIKES_NEW)):
                        raise NotPaired(NOT_ALLOWED)
                    raise TVError("The TV is busy. Try again in a moment.")
                if ev == "ms.error":
                    raise TVError(str((msg.get("data") or {}).get("message", "TV reported an error")))
            # Some firmware follows up with ms.channel.ready; this TV model doesn't, so
            # only give it a brief moment rather than stalling every cold start.
            ws.sock.settimeout(0.25)
            try:
                json.loads(ws.recv())
            except socket.timeout:
                pass
        except TVError:
            ws.close()
            raise
        except (OSError, ConnectionError) as e:
            ws.close()
            if time.time() - asked > POPUP_S:
                raise self._unanswered(ip) from e
            raise TVError(f"Lost the TV while connecting ({e}).") from e
        except BaseException:
            ws.close()
            raise
        ws.sock.settimeout(5.0)
        with self.lock:
            self.ws = ws
        threading.Thread(target=self._reader, args=(ws,), daemon=True).start()

    def _unanswered(self, ip):
        """A long silence. Once can be a TV that's starting up; if it happens again while the TV is on, it's a popup nobody answered."""
        info = describe(ip, timeout=1.5)
        if info and info["power"] == "on":
            self._silent += 1
            if self._silent >= 2:
                return NotPaired(NOT_ALLOWED)
        return TVError("The TV didn't answer. Is it fully switched on?")

    def _start_connect(self, use_token):
        """Start a connection request unless one is already open. There is never more than one."""
        with self.conn:
            if self.ws is not None or self._connecting:
                return
            self._connecting, self._asked_at, self._connect_error, self._patient = True, 0.0, None, False

        def run():
            try:
                self._open(use_token)
                with self.conn:
                    self._refused, self._pair_token_failed = None, False
                    self._tries = self._strikes = self._silent = 0
            except Exception as e:
                with self.conn:
                    if isinstance(e, TVError) and e.needs_pairing:
                        self._refused, self._refused_at = str(e), self._here()
                    else:
                        self._connect_error = e if isinstance(e, TVError) else TVError(f"Connection failed: {e}")
                        self._retry_not_before = time.time() + min(8, 0.5 * 2 ** min(self._tries, 4))
                        self._tries += 1
            finally:
                with self.conn:
                    self._connecting, self._asked_at = False, 0.0
                    self.conn.notify_all()

        threading.Thread(target=run, daemon=True).start()

    def _waiting_for_allow(self):
        with self.conn:
            return self._connecting and self._asked_at > 0 and time.time() - self._asked_at > self._quick()

    def _ensure_connected(self):
        """For a button press: be connected, or say why not - without ever putting up an extra popup."""
        with self.conn:
            if self.ws is not None:
                return
            if not self.cfg.get("token"):
                raise NotPaired("Not paired yet. Tap Pair, then choose Allow on the TV.")
            if self._refused:
                raise NotPaired(self._refused)
            # Wait for the link instead of failing; a hiccup is retried while there's time.
            end, tries = time.time() + 7, 0
            while self.ws is None and not self._refused and not self._waiting_for_allow() and time.time() < end:
                if not self._connecting:
                    if tries and time.time() < self._retry_not_before:
                        self.conn.wait(0.1)
                        continue
                    if tries >= 4 or (tries and isinstance(self._connect_error, Unreachable)):
                        break
                    tries += 1
                    self._start_connect(True)
                self.conn.wait(0.1)
            if self.ws is not None:
                return
            if self._waiting_for_allow():
                raise NotPaired("Choose Allow on the TV screen. You only need to do this once.")
            if self._refused:
                raise NotPaired(self._refused)
            raise self._connect_error or TVError("Still connecting to the TV - try again.")

    def _reader(self, ws):
        """Keeps the socket drained (answers pings) and delivers replies to waiters."""
        while self.ws is ws:
            try:
                msg = json.loads(ws.recv())
            except socket.timeout:
                continue
            except (OSError, ConnectionError, ValueError):
                break
            ev = msg.get("event")
            if DEBUG:  # raw TV messages, for working out how an app's text field behaves
                self.events.append({"t": round(time.time(), 1), "event": ev, "data": json.dumps(msg.get("data"))[:600]})
            # The TV announces its on-screen keyboard (a search box, a login form...).
            if ev == "ms.remote.imeStart":
                self.ime = True
            elif ev == "ms.remote.imeEnd":
                self.ime = False
            for q in list(self._waiters.get(ev, [])):
                q.put(msg)
        with self.lock:
            if self.ws is ws:
                self.ws = None
                self.ime = False
        ws.close()

    def pair(self, timeout=60):
        """The Pair button: the only thing that asks the TV again after it didn't allow us."""
        ws = self.ws
        if ws is not None:
            if ws.alive():
                return {"paired": True, "already": True}
            self._lost(ws)
        if not self.info():
            raise TVError("Can't find the TV on the network. Is it switched on and on this Wi-Fi?")
        with self.conn:
            # Try the saved token first (no popup if the TV still knows it); only if that failed, ask afresh.
            use_token = not self._pair_token_failed
            self._refused, self._retry_not_before = None, 0.0
            self._tries = self._strikes = self._silent = 0
            self._start_connect(use_token)  # does nothing if a request is already waiting on the TV
            self._patient = True
            end = time.time() + max(timeout, APPROVE_S) + 8
            while self.ws is None and not self._refused and time.time() < end:
                if not self._connecting:
                    if self._tries >= 4:
                        break
                    if time.time() >= self._retry_not_before:
                        self._start_connect(use_token)
                        self._patient = True
                self.conn.wait(0.2)
            if self.ws is not None:
                return {"paired": True}
            if self._refused:
                self._pair_token_failed = use_token
                raise NotPaired(self._refused)
            raise self._connect_error or NotPaired("Still waiting for the TV. Choose Allow on its screen.")

    def _lost(self, ws):
        """This link is dead: forget it (unless a newer one has already taken its place)."""
        with self.lock:
            if self.ws is ws:
                self.ws = None
                self.ime = False
        ws.close()

    def _send(self, payload):
        with self._lane:                 # one press at a time, so they reach the TV in order
            for _ in range(3):
                self._ensure_connected()
                ws = self.ws
                if ws is None:
                    continue
                # A link that has been quiet may be dead without anyone noticing, and the press would vanish.
                if time.monotonic() - ws.heard > 2.5 and not ws.alive():
                    self._lost(ws)
                    continue
                try:
                    ws.send(json.dumps(payload))
                    return
                except OSError:
                    self._lost(ws)
        raise TVError("The TV doesn't answer. Try again in a moment.")

    # ---- commands ---------------------------------------------------------
    def key(self, key, cmd="Click"):
        """A button press from the user. (Also tells the on-screen typist its place may be lost.)"""
        self.typer.note_manual_key(key)
        self._press(key, cmd)

    def _press(self, key, cmd="Click"):
        if not KEY_RE.match(key):
            raise TVError(f"Bad key name: {key!r}")
        self._send({"method": "ms.remote.control",
                    "params": {"Cmd": cmd, "DataOfCmd": key, "Option": "false", "TypeOfRemote": "SendRemoteKey"}})

    def _app_state(self, app_id):
        try:
            return http_json(f"http://{self.cfg['ip']}:8001/api/v2/applications/{app_id}", timeout=2)
        except (OSError, ValueError, KeyError):
            return {}

    def app_visible(self, app_id):
        """Is this app currently on the TV screen? (Used to avoid steering the wrong screen.)"""
        if app_id == HOTSTAR_ID:
            return self.live_app() is None      # best available: no app the TV does report is in front
        if app_id == COUCH_ID:
            # Couch TV is sideloaded and the TV never reports it as visible (checked while it was on screen),
            # so the best available test is: it's running, and no app the TV does report is in front.
            return bool(self._app_state(app_id).get("running")) and self.live_app() is None
        return bool(self._app_state(app_id).get("visible"))

    def text(self, s):
        """Put `s` into the text field that's focused on the TV (replaces what's there).

        The TV needs a field in focus - open a search box first; press Enter (KEY_ENTER) to submit.
        """
        if not isinstance(s, str) or len(s) > MAX_TEXT:
            raise TVError(f"Text must be a string of at most {MAX_TEXT} characters.")
        self._send({"method": "ms.remote.control",
                    "params": {"Cmd": base64.b64encode(s.encode("utf-8")).decode(), "DataOfCmd": "base64",
                               "Option": "false", "TypeOfRemote": "SendInputString"}})

    def power(self):
        """Toggle power. If the TV is fully off/unreachable, try Wake-on-LAN instead."""
        ws = self.ws
        if (ws is not None and ws.alive()) or self.info() is not None:
            try:
                self.key("KEY_POWER")
                return {"sent": "key"}
            except NotPaired:
                raise
            except TVError:
                pass
        mac = self.cfg.get("mac")
        if not mac:
            raise TVError("TV is unreachable and its MAC address isn't known for Wake-on-LAN.")
        wake_on_lan(mac, self.cfg.get("ip"))
        return {"sent": "wol", "note": "TV looked off - sent a Wake-on-LAN packet. "
                "(Needs 'Power On with Mobile' enabled in the TV's network settings.)"}

    def volume(self):
        """The TV's volume and mute state from its media-renderer service, or None if it doesn't tell. Only reads."""
        def ask(what):
            service = "urn:schemas-upnp-org:service:RenderingControl:1"
            body = ('<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
                    's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>'
                    f'<u:Get{what} xmlns:u="{service}"><InstanceID>0</InstanceID><Channel>Master</Channel></u:Get{what}></s:Body></s:Envelope>')
            req = urllib.request.Request(f"http://{self.cfg['ip']}:9197/upnp/control/RenderingControl1", data=body.encode(),
                                         headers={"Content-Type": 'text/xml; charset="utf-8"', "SOAPACTION": f'"{service}#Get{what}"'})
            with urllib.request.urlopen(req, timeout=1.2) as r:
                return re.search(rf"<Current{what}>\s*(\w+)", r.read(16384).decode("utf-8", "replace")).group(1)
        try:
            return {"volume": int(ask("Volume")), "muted": ask("Mute").lower() in ("1", "true")}
        except (OSError, ValueError, KeyError, AttributeError):
            return {"volume": None, "muted": None}

    def launch(self, app_id):
        if not APP_ID_RE.match(app_id):
            raise TVError("Bad app id.")
        try:
            http_json(f"http://{self.cfg['ip']}:8001/api/v2/applications/{app_id}", method="POST", timeout=4)
        except urllib.error.HTTPError as e:
            raise TVError(f"TV couldn't open that app (HTTP {e.code}).") from e
        except OSError as e:
            raise TVError(f"Can't reach the TV ({e}).") from e

    def apps(self, force=False):
        """Installed apps. Cached for 10 minutes: they rarely change and listing them is slow.

        Ask the TV for its list first; some models never answer (this one doesn't), so after one
        miss we remember that and go straight to checking the known streaming apps over REST.
        """
        if not force and self._apps_cache and time.time() - self._apps_cache[0] < 600:
            return self._apps_cache[1]
        out = []
        if self._ws_apps_ok is not False:
            try:
                q = queue.Queue()
                self._waiters.setdefault("ed.installedApp.get", []).append(q)
                try:
                    self._send({"method": "ms.channel.emit", "params": {"event": "ed.installedApp.get", "to": "host"}})
                    msg = q.get(timeout=1.5)
                finally:
                    self._waiters["ed.installedApp.get"].remove(q)
                for a in (msg.get("data") or {}).get("data") or []:
                    if a.get("appId") and a.get("name"):
                        out.append({"id": str(a["appId"]), "name": a["name"]})
                self._ws_apps_ok = bool(out)
            except (queue.Empty, ValueError, AttributeError):
                self._ws_apps_ok = False
            except TVError:
                pass  # not paired / unreachable right now: don't conclude anything about the TV model
        if not out:
            for name, app_id in KNOWN_APPS.items():
                try:
                    http_json(f"http://{self.cfg['ip']}:8001/api/v2/applications/{app_id}", timeout=2)
                    out.append({"id": app_id, "name": name})
                except (OSError, ValueError):
                    continue
        if out:
            self._apps_cache = (time.time(), out)
        return out

    def warm(self, info):
        """Open the control socket in the background so the first button press is instant."""
        if info["power"] != "on":
            return
        here = self._here() if self._refused else None
        with self.conn:
            if self._refused and here and here != self._refused_at:
                self._refused, self._pair_token_failed = None, False
                self._tries = self._strikes = self._silent = 0
            if (self.ws is None and not self._connecting and not self._refused and self.cfg.get("token")
                    and time.time() >= self._retry_not_before):
                self._start_connect(True)

    def live_app(self):
        """Name of the known app on the TV screen, or None. A dropped reply keeps the last answer."""
        for name in ("YouTube", "Prime Video", "Netflix", "Apple TV"):
            try:
                d = http_json(f"http://{self.cfg['ip']}:8001/api/v2/applications/{KNOWN_APPS[name]}", timeout=1.2)
            except urllib.error.HTTPError:
                continue                     # not installed on this TV
            except (OSError, ValueError, KeyError):
                return self._live_app        # a missed reply must not look like "the app was closed"
            if d.get("visible"):
                self._live_app = name
                return name
        self._live_app = None
        return None

    def status(self):
        info = self.info()
        if info:
            self.warm(info)
        with self.conn:
            auth = ("ok" if self.ws is not None else "waiting" if self._waiting_for_allow()
                    else "refused" if self._refused else "unpaired" if not self.cfg.get("token") else "ok")
        app = self.live_app() if info and info["power"] == "on" else (None if info else self._live_app)
        # An app the TV can't report as visible: the page offers it, and the person confirms with Start.
        maybe = []
        if info and info["power"] == "on" and app is None:
            maybe = (["Couch TV"] if self._app_state(COUCH_ID).get("running") else []) + ["Hotstar"]
        return {
            "maybe": maybe,
            "reachable": info is not None,
            "power": info["power"] if info else None,
            "name": (info or {}).get("name") or self.cfg.get("name"),
            "model": (info or {}).get("model"),
            "ip": self.cfg.get("ip"),
            "paired": bool(self.cfg.get("token")),
            "auth": auth,
            "connected": self.ws is not None,
            "keyboard": self.ime,
            "app": app,
            "typing": self.typer.status(),
        }


# --------------------------------------------------------------------------- #
# Typing into apps that draw their own keyboard (YouTube): steer it with the D-pad
# --------------------------------------------------------------------------- #
# YouTube's search keyboard ignores the TV's text-input command, so we do what a person
# does: move the highlight to each key and press OK. The layout and moves below were checked
# key-by-key against the real TV (letters page) or read from a photo of it (symbols page).
#
#   letters page ("abc")              symbols page ("sym"), reached with &123, left with ABC
#     A B C D E F G  [Del]              1 2 3 & # ( )  [Del]
#     H I J K L M N  [&123]             4 5 6 @ ! ? :  [ABC]
#     O P Q R S T U  [Lang]             7 8 9 . - _ "
#     V W X Y Z - '                     0 / $ % + [ ]
#     [SPACE] [CLEAR] [SEARCH]          [SPACE] [CLEAR] [SEARCH]
#
# One key at a time. Right from column 7 reaches the key beside the row; Down from the second key
# of the bottom letter row lands on SPACE, and Up from SPACE returns there; SPACE/CLEAR/SEARCH are
# neighbours. Switching pages leaves the highlight on the same spot (&123 <-> ABC).
YT_APP_ID = "111299001912"
YT_PAGES = {
    "abc": {"rows": ["abcdefg", "hijklmn", "opqrstu", "vwxyz-'"], "right": ["Delete", "&123", "Language"]},
    "sym": {"rows": ["123&#()", "456@!?:", '789.-_"', "0/$%+[]"], "right": ["Delete", "ABC"]},
}
YT_HOME = ("abc", "g", 0, 0)  # a fresh search keyboard opens on the letters page with A highlighted
MAX_TYPED = 120
# Keys that move the highlight (or leave the screen): pressing one by hand loses the typist's place.
NAV_KEYS = {"KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT", "KEY_ENTER", "KEY_RETURN", "KEY_HOME",
            "KEY_EXIT", "KEY_MENU", "KEY_SOURCE", "KEY_POWER"}


class NotArmed(TVError):
    """Typing refused: the remote doesn't know where the highlight is."""


class _Aborted(Exception):
    pass


def _build_youtube_graph():
    """Nodes: (page, 'g', row, col) grid keys, (page, 'r', i) keys beside the grid, (page, 'b', name) buttons.
    Edges are (key to press, node reached). Only moves known to be reliable are included."""
    g = {}

    def link(a, key, b):
        g.setdefault(a, []).append((key, b))

    for page, spec in YT_PAGES.items():
        rows = spec["rows"]
        for r, row in enumerate(rows):
            for c in range(len(row)):
                n = (page, "g", r, c)
                if c + 1 < len(row):
                    link(n, "KEY_RIGHT", (page, "g", r, c + 1))
                    link((page, "g", r, c + 1), "KEY_LEFT", n)
                if r + 1 < len(rows):
                    link(n, "KEY_DOWN", (page, "g", r + 1, c))
                    link((page, "g", r + 1, c), "KEY_UP", n)
        for i in range(len(spec["right"])):  # the keys beside the first rows, level with them
            link((page, "g", i, 6), "KEY_RIGHT", (page, "r", i))
            link((page, "r", i), "KEY_LEFT", (page, "g", i, 6))
        link((page, "g", 3, 1), "KEY_DOWN", (page, "b", "space"))
        link((page, "b", "space"), "KEY_UP", (page, "g", 3, 1))
        for a, b in (("space", "clear"), ("clear", "search")):
            link((page, "b", a), "KEY_RIGHT", (page, "b", b))
            link((page, "b", b), "KEY_LEFT", (page, "b", a))
    # &123 and ABC are the same physical key (second key beside the grid); OK flips the page.
    link(("abc", "r", 1), "KEY_ENTER", ("sym", "r", 1))
    link(("sym", "r", 1), "KEY_ENTER", ("abc", "r", 1))
    return g


YT_GRAPH = _build_youtube_graph()
# Every place each character can be typed from (some exist on both pages, e.g. '-' and SPACE).
YT_CHAR_NODES = {}
for _page, _spec in YT_PAGES.items():
    for _r, _row in enumerate(_spec["rows"]):
        for _c, _ch in enumerate(_row):
            YT_CHAR_NODES.setdefault(_ch, []).append((_page, "g", _r, _c))
YT_CHAR_NODES[" "] = [(p, "b", "space") for p in YT_PAGES]
YT_DELETE = [(p, "r", 0) for p in YT_PAGES]
YT_CLEAR = [(p, "b", "clear") for p in YT_PAGES]
YT_SEARCH = [(p, "b", "search") for p in YT_PAGES]


def _bfs(graph, src, dsts):
    """Shortest list of (key, node) steps from src to the nearest of dsts."""
    dsts = set(dsts)
    if src in dsts:
        return []
    seen, queue_ = {src: None}, deque([src])
    while queue_:
        cur = queue_.popleft()
        for key, nxt in graph.get(cur, []):
            if nxt in seen:
                continue
            seen[nxt] = (cur, key)
            if nxt in dsts:
                steps = []
                while seen[nxt]:
                    prev, k = seen[nxt]
                    steps.append((k, nxt))
                    nxt = prev
                return steps[::-1]
            queue_.append(nxt)
    raise TVError("No known route on the on-screen keyboard.")


def _node_label(n):
    if n is None:
        return None
    page, kind = n[0], n[1]
    if kind == "g":
        return YT_PAGES[page]["rows"][n[2]][n[3]].upper()
    return YT_PAGES[page]["right"][n[2]] if kind == "r" else n[2].capitalize()


class Layout:
    """One app's own search keyboard: which presses move the highlight, and where each character is."""

    def __init__(self, app, app_id, graph, home, labels, chars, delete, clear, search=(), pace=1):
        self.pace = pace                    # multiplies the pause between key presses
        self.app, self.app_id, self.graph, self.home, self.labels = app, app_id, graph, home, labels
        self.chars, self.delete, self.clear, self.search = chars, list(delete), list(clear), list(search)
        self.home_label = labels[home]


def _youtube_layout():
    nodes = set(YT_GRAPH) | {n for edges in YT_GRAPH.values() for _, n in edges}
    return Layout("YouTube", YT_APP_ID, YT_GRAPH, YT_HOME, {n: _node_label(n) for n in nodes}, YT_CHAR_NODES,
                  YT_DELETE, YT_CLEAR, YT_SEARCH)


def _rows_layout(app, app_id, rows, vertical):
    """Keyboards made of rows of keys, the last row being SPACE / DELETE / CLEAR. `rows` lists (key, width)."""
    g = {}

    def link(a, key, b):
        g.setdefault(a, []).append((key, b))

    for r, row in enumerate(rows):                      # Left/Right: plain neighbours, never off the end
        for c in range(len(row) - 1):
            link(("g", r, c), "KEY_RIGHT", ("g", r, c + 1))
            link(("g", r, c + 1), "KEY_LEFT", ("g", r, c))
    vertical(rows, link)
    labels = {("g", r, c): (k if len(k) == 1 else k.capitalize()) for r, row in enumerate(rows) for c, (k, _) in enumerate(row)}
    chars = {k: [("g", r, c)] for r, row in enumerate(rows) for c, (k, _) in enumerate(row) if len(k) == 1}
    special = {k: ("g", r, c) for r, row in enumerate(rows) for c, (k, _) in enumerate(row) if len(k) > 1}
    chars[" "] = [special["space"]]
    return Layout(app, app_id, g, ("g", 0, 0), labels, chars, [special["delete"]], [special["clear"]])


def _keys(text):
    return [(ch, 1) for ch in text]


def _prime_vertical(rows, link):
    for r in range(len(rows) - 2):                      # the 6x6 grid: straight up and down
        for c in range(6):
            link(("g", r, c), "KEY_DOWN", ("g", r + 1, c))
            link(("g", r + 1, c), "KEY_UP", ("g", r, c))
    link(("g", 5, 0), "KEY_DOWN", ("g", 6, 0))          # checked on the TV: Down from 5 is Space,
    link(("g", 6, 0), "KEY_UP", ("g", 5, 0))            # and Up from Space returns to 5


def _couch_vertical(rows, link):
    # Transcribed from Couch TV's own code (web/js/screens/search.js, v0.4.0): rows are centred in
    # 10 key units, and Up/Down go to the key whose centre is nearest (a tie goes to the left one).
    centres = []
    for row in rows:
        x, line = (10 - sum(w for _, w in row)) / 2, []
        for _, w in row:
            line.append(x + w / 2)
            x += w
        centres.append(line)

    def nearest(r, centre):
        return min(range(len(centres[r])), key=lambda i: (abs(centres[r][i] - centre), i))

    for r, row in enumerate(rows):
        for c in range(len(row)):
            if r > 0:
                link(("g", r, c), "KEY_UP", ("g", r - 1, nearest(r - 1, centres[r][c])))
            if r < len(rows) - 1:
                link(("g", r, c), "KEY_DOWN", ("g", r + 1, nearest(r + 1, centres[r][c])))


def _hotstar_layout():
    """Hotstar (from photos, corrected on the TV): a letters page and a 123 page. "." is an empty spot, "<" is
    delete. Only moves between keys directly beside/above each other are used, plus SPACE, which is entered
    from and left to the left-most key of the bottom row (v, or 9): on the TV, Up from SPACE went to 9.
    Hotstar also drops presses that arrive quickly, so it is typed at a third of the speed."""
    pages = {"abc": ["abcdefg", "hijklmn", "opqrstu", "vwxyz.<"], "num": ["1234", "5678", "90.<"]}
    entry = {"abc": (3, 0), "num": (2, 0)}
    g, labels, chars, delete = {}, {}, {" ": []}, []

    def link(a, key, b):
        g.setdefault(a, []).append((key, b))

    for page, rows in pages.items():
        for r, row in enumerate(rows):
            for c, ch in enumerate(row):
                if ch == ".":
                    continue
                n = (page, "g", r, c)
                labels[n] = "Delete" if ch == "<" else ch.upper()
                if ch == "<":
                    delete.append(n)
                else:
                    chars[ch] = [n]
                if c + 1 < len(row) and row[c + 1] != ".":
                    link(n, "KEY_RIGHT", (page, "g", r, c + 1))
                    link((page, "g", r, c + 1), "KEY_LEFT", n)
                if r + 1 < len(rows) and c < len(rows[r + 1]) and rows[r + 1][c] != ".":
                    link(n, "KEY_DOWN", (page, "g", r + 1, c))
                    link((page, "g", r + 1, c), "KEY_UP", n)
        space, flip = (page, "b", "space"), (page, "b", "flip")
        labels[space], labels[flip] = "Space", "123" if page == "abc" else "ABC"
        chars[" "].append(space)
        near = (page, "g", *entry[page])
        link(near, "KEY_DOWN", space)
        link(space, "KEY_UP", near)
        link(space, "KEY_RIGHT", flip)
        link(flip, "KEY_LEFT", space)
    link(("abc", "b", "flip"), "KEY_ENTER", ("num", "b", "flip"))   # 123 <-> ABC: highlight stays on that button
    link(("num", "b", "flip"), "KEY_ENTER", ("abc", "b", "flip"))
    return Layout("Hotstar", HOTSTAR_ID, g, ("abc", "g", 0, 0), labels, chars, delete, [], pace=3)


def _netflix_layout():
    """Netflix: SPACE and DELETE are a wide pair above a straight 6x6 grid. Checked on the TV: Down from SPACE
    always lands on b (the key under its middle), wherever the highlight came from."""
    rows = ["abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890"]
    g, space, delete = {}, ("b", "space"), ("b", "delete")

    def link(a, key, b):
        g.setdefault(a, []).append((key, b))

    for r, row in enumerate(rows):
        for c in range(len(row)):
            if c + 1 < len(row):
                link(("g", r, c), "KEY_RIGHT", ("g", r, c + 1))
                link(("g", r, c + 1), "KEY_LEFT", ("g", r, c))
            if r + 1 < len(rows):
                link(("g", r, c), "KEY_DOWN", ("g", r + 1, c))
                link(("g", r + 1, c), "KEY_UP", ("g", r, c))
    for c in range(3):                                  # a b c sit under SPACE, d e f under DELETE
        link(("g", 0, c), "KEY_UP", space)
        link(("g", 0, c + 3), "KEY_UP", delete)
    link(space, "KEY_DOWN", ("g", 0, 1))
    link(space, "KEY_RIGHT", delete)
    link(delete, "KEY_LEFT", space)
    labels = {("g", r, c): ch for r, row in enumerate(rows) for c, ch in enumerate(row)}
    labels.update({space: "Space", delete: "Delete"})
    chars = {ch: [("g", r, c)] for r, row in enumerate(rows) for c, ch in enumerate(row)}
    chars[" "] = [space]
    return Layout("Netflix", KNOWN_APPS["Netflix"], g, ("g", 0, 0), labels, chars, [delete], [])


LAYOUTS = {layout.app: layout for layout in (
    _youtube_layout(),
    _rows_layout("Prime Video", "3201910019365",
                 [_keys(r) for r in ("abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890")]
                 + [[("space", 2), ("delete", 2), ("clear", 2)]], _prime_vertical),
    _rows_layout("Couch TV", "CouchTV001.CouchTV",
                 [_keys(r) for r in ("qwertyuiop", "asdfghjkl", "zxcvbnm", "1234567890")]
                 + [[("space", 4), ("delete", 3), ("clear", 3)]], _couch_vertical),
    _hotstar_layout(),
    _netflix_layout(),
)}


class OnScreenTyper:
    """Keeps the typed text on the TV equal to the text on the phone, one keypress at a time.

    It tracks where the highlight is. That only works if nothing else moves it, so typing
    requires 'arming' (search open, A highlighted) and disarms if you press a D-pad key yourself.
    """

    def __init__(self, tv):
        self.tv = tv
        self.delay = float(os.environ.get("TVREMOTE_KEY_DELAY", "0.12"))
        self.cv = threading.Condition()
        self.armed = self.busy = self.submit = False
        self.pos = None       # where we believe the highlight is
        self.typed = ""       # what we believe is in the TV's search box
        self.target = ""      # what the phone wants there
        self.error = None
        self.gen = 0          # bumped whenever the state is reset, to abort work in flight
        self.layout = LAYOUTS["YouTube"]
        threading.Thread(target=self._run, daemon=True).start()

    # ---- called from the web handlers
    def arm(self, app="YouTube"):
        """`app`'s search keyboard is open, highlight on its first key and the box empty: start from here."""
        layout = LAYOUTS.get(app)
        if layout is None:
            raise TVError(f"There's no keyboard map for {app}.")
        with self.cv:
            self.gen += 1
            self.layout, self.pos = layout, layout.home
            self.armed, self.typed, self.target, self.submit, self.error = True, "", "", False, None
            self.cv.notify_all()
        return self.status()

    def disarm(self, why=None):
        with self.cv:
            self.gen += 1
            self.armed, self.pos, self.submit, self.error = False, None, False, why
            self.cv.notify_all()

    def note_manual_key(self, key):
        if self.armed and key in NAV_KEYS:
            self.disarm("You moved the highlight yourself, so the remote lost its place. "
                        f"Put the highlight back on {self.layout.home_label}, with an empty search box, and tap Start.")

    def _require_armed(self):
        if not self.armed:
            raise NotArmed(self.error or f"Open {self.layout.app}'s search so the keyboard shows with "
                                         f"{self.layout.home_label} highlighted, then tap Start.")

    def set_text(self, text):
        low = str(text).lower()
        with self.cv:
            self._require_armed()
            known = self.layout.chars
            self.target = "".join(ch for ch in low if ch in known)[:MAX_TYPED]
            self.cv.notify_all()
        return {"dropped": "".join(sorted({ch for ch in low if ch not in known})), "typing": self.status()}

    def request_submit(self):
        with self.cv:
            self._require_armed()
            if self.layout.search:          # others have no Search button: results update as you type
                self.submit = True
                self.cv.notify_all()
        return {"typing": self.status()}

    def status(self):
        with self.cv:
            return {"app": self.layout.app, "armed": self.armed, "busy": self.busy,
                    "cursor": self.layout.labels.get(self.pos), "typed": self.typed, "error": self.error}

    # ---- the worker
    def _run(self):
        while True:
            with self.cv:
                self.cv.wait_for(lambda: self.armed and (self.typed != self.target or self.submit))
                self.busy, gen = True, self.gen
            try:
                self._work(gen)
            except _Aborted:
                pass
            except Exception as e:  # TV unreachable, unpaired...: stop and make the user re-sync
                self.disarm(str(e) if isinstance(e, TVError) else f"{type(e).__name__}: {e}")
            finally:
                with self.cv:
                    self.busy = False

    def _live(self, gen):
        with self.cv:
            if not self.armed or gen != self.gen:
                raise _Aborted()

    def _press(self, key, gen):
        self._live(gen)
        self.tv._press(key)

    def _goto(self, nodes, gen):
        """Move the highlight to the nearest of `nodes`. OK presses on the way are page switches."""
        for key, nxt in _bfs(self.layout.graph, self.pos, nodes):
            self._press(key, gen)
            with self.cv:
                if gen != self.gen:      # state was reset while the key was in flight: don't overwrite it
                    raise _Aborted()
                self.pos = nxt
            time.sleep(self.delay * self.layout.pace * (2 if key == "KEY_ENTER" else 1))  # a page switch redraws the keyboard

    def _enter(self, gen):
        self._press("KEY_ENTER", gen)
        time.sleep(self.delay * self.layout.pace * 1.5)

    def _work(self, gen):
        layout = self.layout
        if not self.tv.app_visible(layout.app_id):
            raise TVError(f"{layout.app} isn't on the TV screen. Open its search page, then tap Start.")
        while True:
            with self.cv:
                if not self.armed or gen != self.gen:
                    return
                typed, target, submit = self.typed, self.target, self.submit
            keep = 0
            while keep < min(len(typed), len(target)) and typed[keep] == target[keep]:
                keep += 1
            if not target and typed and layout.clear:      # phone box emptied: use the CLEAR button (if there is one)
                self._goto(layout.clear, gen)
                self._enter(gen)
                done = ""
            elif len(typed) > keep:                        # a character was deleted: press Del
                self._goto(layout.delete, gen)
                self._enter(gen)
                done = typed[:-1]
            elif len(typed) < len(target):                 # a character was added: press its key
                ch = target[len(typed)]
                self._goto(layout.chars[ch], gen)
                self._enter(gen)
                done = typed + ch
            elif submit:                                   # all typed: press SEARCH
                self._goto(layout.search, gen)
                self._enter(gen)
                with self.cv:                              # keyboard is gone; next search must be re-armed
                    if gen == self.gen:
                        self.armed, self.pos, self.typed, self.target, self.submit = False, None, "", "", False
                return
            else:
                return
            with self.cv:
                if gen != self.gen:
                    return
                self.typed = done


# --------------------------------------------------------------------------- #
# web server
# --------------------------------------------------------------------------- #
MANIFEST = {
    "name": "TV Remote", "short_name": "TV Remote", "start_url": "/", "display": "standalone",
    "background_color": "#0e1116", "theme_color": "#0e1116",
    "icons": [{"src": "/icon.svg", "sizes": "any", "type": "image/svg+xml", "purpose": "any"}],
}
ICON_SVG = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 96 96"><rect width="96" height="96" rx="22" fill="#1a1f27"/>'
    '<rect x="30" y="12" width="36" height="72" rx="12" fill="#232a35" stroke="#4c8dff" stroke-width="3"/>'
    '<circle cx="48" cy="28" r="6" fill="#e5484d"/><circle cx="48" cy="52" r="10" fill="none" stroke="#4c8dff" stroke-width="3"/>'
    '<rect x="40" y="68" width="16" height="4" rx="2" fill="#4c8dff"/></svg>'
)


def make_handler(tv, quiet):
    ui_files = {"/" + f.relative_to(UI).as_posix(): f for f in UI.rglob("*") if f.suffix in UI_TYPES}
    ui_files["/"] = UI / "index.html"

    class Handler(BaseHTTPRequestHandler):
        server_version = "tvremote"

        def log_message(self, fmt, *args):
            if not quiet:
                sys.stderr.write("%s %s\n" % (self.address_string(), fmt % args))

        # -- plumbing
        def _send(self, code, body, ctype="application/json"):
            if not isinstance(body, bytes):
                body = json.dumps(body).encode()
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            self.wfile.write(body)

        def _host_ok(self):
            # Refuse odd Host headers (DNS-rebinding guard): only IP literals / localhost.
            if HOST_RE.match(self.headers.get("Host", "")):
                return True
            self._send(403, {"ok": False, "error": "Open this page by IP address or localhost."})
            return False

        def _run(self, fn):
            try:
                self._send(200, {"ok": True, **(fn() or {})})
            except TVError as e:
                self._send(409 if e.needs_pairing else 502,
                           {"ok": False, "error": str(e), "needs_pairing": e.needs_pairing})
            except Exception as e:  # never let a handler thread die silently
                self._send(500, {"ok": False, "error": f"{type(e).__name__}: {e}"})

        # -- routes
        def do_GET(self):
            if not self._host_ok():
                return
            path = self.path.split("?", 1)[0]
            if path in ui_files:                 # only what was in the folder at the start: no path tricks
                self._send(200, ui_files[path].read_bytes(), UI_TYPES[ui_files[path].suffix])
            elif path == "/api/status":
                self._run(lambda: {"status": tv.status()})
            elif path == "/api/volume":
                self._run(tv.volume)
            elif path == "/api/apps":
                self._run(lambda: {"apps": tv.apps(force="refresh=1" in self.path)})
            elif path == "/api/events" and DEBUG:
                self._run(lambda: {"events": list(tv.events)})
            elif path == "/manifest.webmanifest":
                self._send(200, MANIFEST, "application/manifest+json")
            elif path == "/icon.svg":
                self._send(200, ICON_SVG.encode(), "image/svg+xml")
            elif path == "/favicon.ico":
                self._send(204, b"", "image/x-icon")
            else:
                self._send(404, {"ok": False, "error": "not found"})

        def do_POST(self):
            if not self._host_ok():
                return
            # Requiring JSON + a custom header forces a CORS preflight for cross-site
            # pages, which we never answer - so other websites can't press your buttons.
            if "application/json" not in self.headers.get("Content-Type", "") or self.headers.get("X-Remote") != "1":
                return self._send(403, {"ok": False, "error": "forbidden"})
            try:
                n = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(min(n, 16384)) or b"{}")  # room for 500 chars of escaped unicode
            except (ValueError, OSError):
                return self._send(400, {"ok": False, "error": "bad request"})
            path = self.path.split("?", 1)[0]
            if path == "/api/key":
                self._run(lambda: tv.key(str(body.get("key", ""))))
            elif path == "/api/text":
                self._run(lambda: tv.text(body.get("text", "")))
            elif path == "/api/type/arm":
                self._run(lambda: {"typing": tv.typer.arm(str(body.get("app") or "YouTube"))})
            elif path == "/api/type/stop":
                self._run(lambda: (tv.typer.disarm(), {"typing": tv.typer.status()})[1])
            elif path == "/api/type/submit":
                self._run(tv.typer.request_submit)
            elif path == "/api/type":
                self._run(lambda: tv.typer.set_text(body.get("text", "")))
            elif path == "/api/power":
                self._run(tv.power)
            elif path == "/api/app":
                self._run(lambda: tv.launch(str(body.get("id", ""))))
            elif path == "/api/pair":
                self._run(tv.pair)
            elif path == "/api/discover":
                self._run(lambda: {"tvs": discover(3)})
            elif path == "/api/config":
                self._run(lambda: tv.set_ip(str(body.get("ip", ""))))
            else:
                self._send(404, {"ok": False, "error": "not found"})

    return Handler


def lan_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.0.2.1", 9))  # no packet is sent; just picks the outbound interface
        ip = s.getsockname()[0]
        s.close()
        return ip
    except OSError:
        return None


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #
def ensure_configured(cfg, tv):
    if cfg.get("ip"):
        return
    print("No TV configured - looking on the network...", file=sys.stderr)
    tvs = discover(4)
    if len(tvs) == 1:
        tv._adopt(tvs[0])
        print(f"Found {tvs[0]['name']} ({tvs[0]['model']}) at {tvs[0]['ip']}", file=sys.stderr)
    elif not tvs:
        sys.exit("No Samsung TV found. Check it's on and on the same Wi-Fi, or put its IP in config.json as {\"ip\": \"...\"}.")
    else:
        sys.exit("Several Samsung TVs found; put the right IP in config.json:\n" +
                 "\n".join(f"  {t['ip']}  {t['name']} ({t['model']})" for t in tvs))


def main():
    ap = argparse.ArgumentParser(description="Web remote for Samsung Tizen TVs")
    ap.add_argument("command", nargs="?", default="serve", choices=["serve", "pair", "key", "text", "discover"])
    ap.add_argument("arg", nargs="?", help="key name for 'key' (e.g. KEY_VOLUP), or the text for 'text'")
    ap.add_argument("--port", type=int, default=int(os.environ.get("TVREMOTE_PORT", DEFAULT_PORT)))
    ap.add_argument("--lan", action="store_true", help="listen on the Wi-Fi so other devices can use the remote")
    ap.add_argument("--quiet", action="store_true", help="don't log requests")
    args = ap.parse_args()

    if args.command == "discover":
        for t in discover(4):
            print(f"{t['ip']:<15} {t['name']}  [{t['model']}]  mac={t['mac']}  power={t['power']}")
        return

    cfg = load_config()
    tv = TV(cfg)
    ensure_configured(cfg, tv)

    if args.command == "pair":
        print(f"Asking the TV at {cfg['ip']} to pair - choose ALLOW on the TV screen (waiting up to 60s)...")
        try:
            tv.pair()
        except TVError as e:
            sys.exit(f"Pairing failed: {e}")
        print("Paired. Token saved to config.json.")
        return

    if args.command == "key":
        if not args.arg:
            sys.exit("usage: tvremote.py key KEY_NAME")
        try:
            tv.key(args.arg.upper())
        except TVError as e:
            sys.exit(str(e))
        time.sleep(0.3)  # let the frame flush before the process exits
        return

    if args.command == "text":
        if args.arg is None:
            sys.exit('usage: tvremote.py text "what to type"  (a text field must be focused on the TV)')
        try:
            tv.text(args.arg)
        except TVError as e:
            sys.exit(str(e))
        time.sleep(0.3)
        return

    host ="0.0.0.0" if args.lan else "127.0.0.1"
    try:
        srv = ThreadingHTTPServer((host, args.port), make_handler(tv, args.quiet))
    except OSError as e:
        sys.exit(f"Can't listen on port {args.port}: {e} (already running? try --port)")
    srv.daemon_threads = True
    print(f"TV remote for {cfg.get('name') or cfg['ip']} ({cfg['ip']})")
    print(f"  on this device : http://localhost:{args.port}")
    if args.lan:
        ip = lan_ip()
        if ip:
            print(f"  on your Wi-Fi  : http://{ip}:{args.port}   (anyone on this network can use it)")
    else:
        print("  (add --lan to let other devices on the Wi-Fi use it)")
    if not cfg.get("token"):
        print("  Not paired yet: open the page and press Pair, then choose Allow on the TV.")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        print("\nbye")


if __name__ == "__main__":
    main()
