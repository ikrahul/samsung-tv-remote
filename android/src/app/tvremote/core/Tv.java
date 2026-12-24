package app.tvremote.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * A Samsung Tizen TV: pairing, keys, text input, apps and power over the TV's websocket/REST API.
 *
 * How the connection works
 *  - One "keeper" thread owns it: it connects, checks every few seconds that the link is really alive, and
 *    reconnects. The screen only reads the result (status()), so nothing depends on how often it asks.
 *  - A button press waits for the link instead of failing, and is only sent once the link has proved itself.
 *
 * Pairing: "Allow once, never again"
 *  - A token the TV has accepted on this phone is TRUSTED. Trouble with a trusted token (slow, busy, starting or
 *    unreachable TV, sleeping phone) is a connection problem, never a pairing problem, and is simply retried.
 *  - "The TV isn't accepting this phone" is only concluded from evidence: the TV said so after a popup had time to
 *    be on screen, or said so several times in a row. Time the phone spent asleep never counts as evidence.
 *  - The TV ties a token to the phone's network identity: a phone has a different (random) hardware address on every
 *    Wi-Fi, so to the TV it is a different phone on each. The app therefore keeps one token PER WI-FI ("keys").
 *  - A request that may have put a popup on the TV stays open until it is answered, there is never a second one
 *    next to it, and after a real refusal only the Pair button (or the next visit to the app) asks again.
 */
public final class Tv implements Typer.Keys {
    /** Where the TV's address and pairing token are remembered between runs. */
    public interface Store {
        /** What was saved before, or null. */
        String load();
        /** What the app shipped with, or null. */
        String defaults();
        /** Must be on disk when this returns; false if it couldn't be written. */
        boolean save(String json);
    }

    /** What the core needs from the phone. */
    public interface Hooks {
        void beforeDiscover();
        void afterDiscover();
        /** False only if the phone is certainly not on a Wi-Fi network. */
        boolean onWifi();
        /** The Wi-Fi's band ("2", "5", "6") or null. Helps to tell two Wi-Fis of one router apart. */
        String band();
        /** A fresh, unconnected socket on the network the TV is on. */
        java.net.Socket socket() throws IOException;
    }

    /** How this remote shows up in the TV's device list. The pairing token belongs to this name. */
    static final String APP_NAME = "Phone Remote";
    static final int MAX_TEXT = 500;
    static final Pattern KEY_RE = Pattern.compile("^KEY_[A-Z0-9_]{1,32}$");
    static final Pattern APP_ID_RE = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final boolean DISCOVERY = !"1".equals(System.getenv("TVREMOTE_NO_DISCOVERY"));

    private static final Map<String, String> KNOWN_APPS = new LinkedHashMap<>();
    private static final String COUCH_ID = "CouchTV001.CouchTV";
    static {
        KNOWN_APPS.put("Netflix", "3201907018807");
        KNOWN_APPS.put("YouTube", "111299001912");
        KNOWN_APPS.put("Prime Video", "3201910019365");
        KNOWN_APPS.put("Apple TV", "3201807016597");
        KNOWN_APPS.put("Disney+", "3201901017640");
        KNOWN_APPS.put("Spotify", "3201606009684");
        KNOWN_APPS.put("Couch TV", COUCH_ID);
    }

    // ---- timings, in ms. Measured on the TV: a known phone is accepted in 0.3-3 s, a ping comes back in ~10 ms.
    private static final int CONNECT_MS = 3_000;             // TCP/TLS steps
    private static final long PRESS_WAIT_MS = 7_000;         // how long a press waits for the link before giving up
    private static final long CHECK_AFTER_MS = 2_500;        // a link silent for longer must prove itself before a press
    private static final long PING_MS = 700;
    private static final long HEARTBEAT_MS = 4_000;
    private static final long POPUP_MS = 10_000;             // an answer later than this means a popup was on screen
    private static final long ASK_UNTRUSTED_MS = 5_000;      // new phone: say "look at the TV" after this long
    private static final long ASK_TRUSTED_MS = 15_000;       // known phone: only after this long
    private static final long SILENT_TRUSTED_MS = 40_000;    // known phone, no answer at all: start over
    private static final long APPROVE_MS = 120_000;          // how long a request waits for the person to press Allow
    private static final long WAKE_MS = 30_000;
    private static final long[] BACKOFF_MS = {500, 1_000, 2_000, 4_000, 8_000};
    private static final int STRIKES_TRUSTED = 6, STRIKES_NEW = 2;   // quick "no"s in a row that count as a real no

    private static final String MSG_UNPAIRED = "This phone isn't paired yet. Tap Pair, then choose Allow on the TV.";
    private static final String MSG_REFUSED = "The TV isn't accepting this phone. Tap Pair, then choose Allow on the TV.";
    private static final String MSG_ASKING = "Look at the TV and choose Allow. You only need to do this once.";
    private static final String MSG_CONNECTING = "Still connecting to the TV. Try again in a moment.";
    private static final String MSG_STANDBY = "The TV is asleep. Tap Power to turn it on.";
    private static final String MSG_NO_TV = "No TV set up yet. Open settings and tap Find my TV.";

    private final Store store;
    private final Hooks hooks;
    public final Journal journal;
    private final JSONObject cfg;                             // guarded by itself
    private final Map<String, List<BlockingQueue<JSONObject>>> waiters = new ConcurrentHashMap<>();
    private final ReentrantLock lane = new ReentrantLock(true);   // presses go out one at a time, first come first served
    public final Typer typer;

    // ---- connection state, guarded by conn
    private final Object conn = new Object();
    private Ws ws;                                            // non-null = accepted by the TV and not known to be dead
    private boolean connecting;
    private long pendingAwake;                                // how long the open request has waited, sleep not counted
    private Ws pending;                                       // the open request itself
    private boolean pendingAsleep;                            // it was sent while the TV wasn't on
    private boolean patient;                                  // the person is dealing with a popup: never cut it off
    private boolean refused;
    private volatile String address;                          // this phone's address, as the TV saw it at the last connection
    private long refusedAt;
    private boolean pairWithTokenFailed;
    private int tries, strikes, silent;
    private long retryAt;
    private boolean suspect;                                  // back from the background: prove the link before trusting it
    private boolean foreground = true;
    private long backgroundAt;
    private boolean nudged;
    private Net.Info info;                                    // last answer from the TV's info page...
    private long infoAt = Long.MIN_VALUE / 2;
    private int infoMisses;                                   // ...and how many asks in a row went unanswered since
    private long offlineSince;
    private long nextDiscovery;
    private boolean discovering;
    private boolean waking;
    private long lastPower = Long.MIN_VALUE / 2;
    private String notice;
    private int noticeId;

    private volatile boolean ime;
    private volatile String liveApp;                          // name of the known app on screen, as last seen
    private long appsAt;
    private JSONArray appsCache;                              // guarded by appsLock
    private final Object appsLock = new Object();

    public Tv(Store store, Hooks hooks, Journal journal) {
        this.store = store;
        this.hooks = hooks;
        this.journal = journal;
        JSONObject saved = J.parse(store.load()), shipped = J.parse(store.defaults());
        if (shipped == null) shipped = new JSONObject();
        JSONObject c = saved != null ? saved : new JSONObject();
        // Anything missing (first start, damaged or cleared settings) comes from what the app shipped with.
        for (String k : new String[]{"ip", "udn", "mac", "name", "token"})
            if (J.str(c, k) == null && J.str(shipped, k) != null) J.put(c, k, J.str(shipped, k));
        // Versions before 2.0 didn't note which token had been accepted, but a saved one that isn't the shipped token
        // was handed out by the TV to this very phone.
        String token = J.str(c, "token");
        if (saved != null && J.str(shipped, "ip") != null && token != null && J.str(c, "accepted") == null && J.str(saved, "token") != null
                && !token.equals(J.str(shipped, "token"))) J.put(c, "accepted", token);
        this.cfg = c;
        this.typer = new Typer(this);
        journal.log("start: " + (saved == null ? "no saved settings" : "settings loaded") + ", token "
                + (token == null ? "missing" : trusted() ? "known good" : "not used on this phone yet"));
        daemon("tv-keeper", this::keep);
    }

    private static void daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private static long now() { return System.nanoTime() / 1_000_000; }

    // ------------------------------------------------------------------ settings
    private String cfgStr(String k) { synchronized (cfg) { return J.str(cfg, k); } }

    /** Has the TV accepted this phone on the Wi-Fi it's on now (as far as we can tell before connecting)? */
    private boolean trusted() { return keyFor(address).known; }

    // ---- one token per Wi-Fi. cfg "keys" = [{ip, band, token}], newest first.
    private static final class Key {
        final String token;
        final boolean known;      // the TV handed it out, or accepted it, on this very Wi-Fi
        Key(String token, boolean known) { this.token = token; this.known = known; }
    }

    /** The token for the Wi-Fi where this phone has the given address: same address, else same band, else the latest one. */
    private Key keyFor(String ip) {
        String band = hooks.band();
        synchronized (cfg) {
            JSONArray keys = cfg.optJSONArray("keys");
            String last = J.str(cfg, "token");
            if (last == null) return new Key(null, false);
            // From before 2.2: one token, and no note of the Wi-Fi it belongs to.
            if (keys == null || keys.length() == 0) return new Key(last, last.equals(J.str(cfg, "accepted")));
            String byBand = null;
            for (int i = 0; i < keys.length(); i++) {
                JSONObject k = keys.optJSONObject(i);
                String t = J.str(k, "token");
                if (t == null) continue;
                if (ip != null && ip.equals(J.str(k, "ip"))) return new Key(t, true);
                if (byBand == null && band != null && band.equals(J.str(k, "band"))) byBand = t;     // the router gave us a new address
            }
            return byBand != null ? new Key(byBand, true) : new Key(last, ip == null);
        }
    }

    /** The TV accepted this token here. Returns true if that was news. */
    private boolean remember(String token, String ip) {
        String band = hooks.band();
        synchronized (cfg) {
            JSONArray old = cfg.optJSONArray("keys"), keys = new JSONArray();
            JSONObject first = old != null ? old.optJSONObject(0) : null;
            boolean same = token.equals(J.str(cfg, "token")) && token.equals(J.str(cfg, "accepted")) && first != null
                    && token.equals(J.str(first, "token")) && ip.equals(J.str(first, "ip")) && (band == null || band.equals(J.str(first, "band")));
            if (same) return false;
            JSONObject mine = J.obj("ip", ip, "token", token);
            if (band != null) J.put(mine, "band", band);
            keys.put(mine);
            for (int i = 0; old != null && i < old.length() && keys.length() < 8; i++) {
                JSONObject k = old.optJSONObject(i);
                if (k != null && !ip.equals(J.str(k, "ip")) && !token.equals(J.str(k, "token"))) keys.put(k);
            }
            J.put(cfg, "keys", keys);
            J.put(cfg, "token", token);
            J.put(cfg, "accepted", token);
        }
        save();
        return true;
    }

    private void put(String k, String v) { if (v != null) synchronized (cfg) { J.put(cfg, k, v); } }

    private void save() {
        synchronized (cfg) {
            String json = cfg.toString();
            if (!store.save(json) && !store.save(json)) journal.log("COULD NOT SAVE SETTINGS");
        }
    }

    private void remember(Net.Info i) {
        put("ip", i.ip); put("udn", i.udn); put("mac", i.mac); put("name", i.name);
        save();
    }

    // ------------------------------------------------------------------ lifecycle, called by the app
    // These three only set flags (they are called on the phone's main thread); the keeper does the talking.
    /** The app is on screen. */
    public void foreground() {
        synchronized (conn) {
            if (!foreground) journal.log("app opened");
            foreground = true;
            suspect = true;
            offlineSince = 0;
            nextDiscovery = 0;
            startAfresh("new visit");
            nudge();
        }
    }

    /** The app left the screen. The link is closed properly soon after, instead of being left to die. */
    public void background() {
        synchronized (conn) {
            if (!foreground) return;
            journal.log("app left the screen");
            foreground = false;
            backgroundAt = now();
            nudge();
        }
    }

    /** The phone joined, left or changed networks: whatever we knew about the link is out of date. */
    public void networkChanged(String what) {
        synchronized (conn) {
            journal.log("network: " + what);
            suspect = true;
            infoMisses = 0;
            nextDiscovery = 0;
            address = null;
            if (refused) { refused = false; journal.log("another network: the TV may know this phone there"); }
            pairWithTokenFailed = false;
            startAfresh("network changed");
            nudge();
        }
    }

    /** Forget past connection trouble. A real refusal is forgotten too, but not more than once a minute. */
    private void startAfresh(String why) {                    // holds conn
        tries = 0; strikes = 0; silent = 0;
        retryAt = 0;
        if (refused && now() - refusedAt > 60_000) { refused = false; journal.log("will ask the TV again (" + why + ")"); }
    }

    private void nudge() { nudged = true; conn.notifyAll(); }   // holds conn

    // ------------------------------------------------------------------ the keeper
    private void keep() {
        while (true) {
            long pause;
            try {
                pause = tick();
            } catch (RuntimeException e) {                       // must never die: without it nothing reconnects
                journal.log("keeper: " + e);
                pause = 2_000;
            }
            synchronized (conn) {
                long end = now() + pause, left;
                while (!nudged && (left = end - now()) > 0) {
                    try { conn.wait(left); } catch (InterruptedException e) { return; }
                }
                nudged = false;
            }
        }
    }

    /** Looks after the connection once; returns how long to rest. */
    private long tick() {
        Ws w;
        boolean check;
        synchronized (conn) {
            w = ws;
            if (!foreground) {
                long away = now() - backgroundAt;
                // Don't cut off a popup that's being answered with another remote, or typing in progress.
                boolean needed = connecting || (typer.isBusy() && away < 60_000);
                if (away < 2_500) return 2_500 - away + 20;
                if (needed) return 500;
                if (w == null) return 60_000;
            }
            check = suspect || (w != null && w.quietFor() > HEARTBEAT_MS - 500);
            suspect = false;
        }
        if (!isForeground()) { lost(w, "app is in the background"); return 60_000; }

        if (w != null) {
            if (check && !w.alive(PING_MS) && !w.alive(PING_MS * 2)) lost(w, "the TV stopped answering");
            else { if (sinceInfo() > HEARTBEAT_MS - 200) look(false); return HEARTBEAT_MS; }
        }

        Net.Info i = look(true);
        if (i == null) return offline();
        synchronized (conn) {
            offlineSince = 0;
            if (!"on".equals(i.power)) return 1_500;
            if (ws != null) return HEARTBEAT_MS;
            if (connecting) return 2_000;
            if (refused || cfgStr("token") == null) return 3_000;
            long wait = retryAt - now();
            if (wait > 0) return wait;
            begin(true);
            return 1_000;
        }
    }

    private boolean isForeground() { synchronized (conn) { return foreground; } }

    private long sinceInfo() { synchronized (conn) { return now() - infoAt; } }

    /** Asks the TV's info page and records the answer. Tries twice, because the TV sometimes misses one. */
    private Net.Info look(boolean twice) {
        String ip = cfgStr("ip"), udn = cfgStr("udn");
        Net.Info i = ip == null ? null : Net.describe(ip, 1_500);
        if (i == null && ip != null && twice) i = Net.describe(ip, 1_500);
        if (i != null && udn != null && i.udn != null && !udn.equals(i.udn)) {
            journal.log("another device now has the TV's old address");
            i = null;
        }
        Ws stale = null;
        synchronized (conn) {
            if (i == null) { infoMisses += twice ? 2 : 1; return null; }
            String before = info == null || infoMisses > 1 ? "?" : info.power;
            if (!i.power.equals(before)) journal.log("TV is " + i.power);
            if (infoMisses > 1 || !i.power.equals(before)) { tries = 0; retryAt = 0; }     // it's back: failures while it was gone don't count
            info = i; infoAt = now(); infoMisses = 0;
            if (pendingAsleep && "on".equals(i.power)) stale = pending;     // asked while it slept: that request is lost
        }
        if (stale != null) stale.close();
        return i;
    }

    /** Nothing answers at the saved address: keep looking, and now and then search for the TV elsewhere. */
    private long offline() {
        long since;
        boolean search;
        synchronized (conn) {
            boolean first = cfgStr("ip") == null;              // no TV yet: look for one right away
            if (offlineSince == 0) { offlineSince = now(); nextDiscovery = now() + (first ? 0 : 5_000); journal.log(first ? "no TV set up yet" : "TV doesn't answer"); }
            since = now() - offlineSince;
            search = DISCOVERY && !discovering && !waking && now() >= nextDiscovery;
            if (search) { discovering = true; nextDiscovery = now() + (since < 90_000 ? 60_000 : 300_000); }
        }
        if (search) daemon("tv-search", this::search);
        return since < 120_000 ? 1_000 : 5_000;
    }

    /** The TV's address may have changed (routers do that): find the same TV by its identity. */
    private void search() {
        try {
            hooks.beforeDiscover();
            List<Net.Info> found = Net.discover(2_500);
            if (cfgStr("ip") == null && found.size() > 1) {       // which one is the person's to say
                synchronized (conn) { notice = "Found " + found.size() + " TVs. Open settings and tap Find my TV to choose."; noticeId++; }
                return;
            }
            for (Net.Info c : found) {
                String udn = cfgStr("udn"), ip = cfgStr("ip");
                if (udn != null ? udn.equals(c.udn) : ip == null) {
                    if (!c.ip.equals(ip)) {
                        journal.log("found the TV at a new address");
                        remember(c);
                        synchronized (conn) { startAfresh("new address"); }
                    }
                    break;
                }
            }
        } catch (RuntimeException e) {
            journal.log("search failed: " + e);
        } finally {
            hooks.afterDiscover();
            synchronized (conn) { discovering = false; nudge(); }
        }
    }

    // ------------------------------------------------------------------ connecting
    /** Starts a connection request unless one is open. There is never more than one. Caller holds conn. */
    private void begin(final boolean useToken) {
        if (ws != null || connecting) return;
        connecting = true;
        pendingAwake = 0;
        patient = false;
        pendingAsleep = info == null || infoMisses > 0 || !"on".equals(info.power);
        daemon("tv-connect", () -> {
            try {
                connect(useToken);
            } catch (RuntimeException e) {
                failed("unexpected: " + e, 0);
            } finally {
                synchronized (conn) { connecting = false; pending = null; pendingAsleep = false; nudge(); }
            }
        });
    }

    private void connect(boolean useToken) {
        String ip = cfgStr("ip");
        if (ip == null) return;
        final Key[] used = {new Key(null, false)};
        final String[] here = {null};
        Ws.Path path = local -> {
            boolean moved = !local.equals(address);
            here[0] = address = local;
            if (useToken) used[0] = keyFor(local);
            if (moved) journal.log("on this Wi-Fi the TV " + (used[0].known ? "knows this phone" : "hasn't met this phone yet"));
            return "/api/v2/channels/samsung.remote.control?name=" + Base64.getEncoder().encodeToString(APP_NAME.getBytes(StandardCharsets.UTF_8))
                    + (used[0].token != null ? "&token=" + used[0].token : "");
        };
        final LinkedBlockingQueue<JSONObject> inbox = new LinkedBlockingQueue<>();
        final JSONObject ended = new JSONObject();
        final Ws[] self = new Ws[1];
        long t0 = now();
        final Ws w;
        try {
            w = self[0] = Ws.connect(hooks.socket(), ip, 8002, path, true, CONNECT_MS);
            w.start(new Ws.Listener() {
                public void onText(String text) {
                    JSONObject m = J.parse(text);
                    if (m == null) return;
                    String ev = J.str(m, "event");
                    if (ev != null && (ev.startsWith("ms.channel.") || ev.equals("ms.error"))) inbox.offer(m);
                    else heard(ev, m);
                }
                public void onClosed(String why) {
                    inbox.offer(ended);
                    lost(self[0], why);
                }
            });
        } catch (IOException e) {
            failed("no connection (" + e.getMessage() + ")", 0);
            return;
        }

        final boolean trusted = used[0].known;
        long awake = 0, probeAt = 6_000;
        int mute = 0;
        synchronized (conn) { pending = w; }
        while (true) {
            long a = now();
            JSONObject m;
            try { m = inbox.poll(400, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { w.close(); return; }
            awake += Math.min(now() - a, 600);                // a jump means the phone was asleep: that isn't waiting
            boolean calm, lostCause;
            synchronized (conn) {
                pendingAwake = awake;
                calm = trusted && !patient;
                lostCause = pendingAsleep && info != null && infoMisses == 0 && "on".equals(info.power);
                conn.notifyAll();
            }
            if (m == null) {
                // A TV that is showing a popup still answers pings; one that is hung doesn't.
                if (awake >= probeAt) {
                    boolean pong = w.alive(1_000);
                    probeAt = awake + 3_000;
                    if (mute == 0 || !pong) journal.log("waiting for the TV's answer, " + awake / 1000 + " s (link " + (pong ? "alive" : "silent") + ")");
                    mute = pong ? 0 : mute + 1;
                }
                if (calm && mute >= 3) { w.close(); failed("the TV accepted the call but went silent", awake); return; }
                if (awake < (calm ? SILENT_TRUSTED_MS : APPROVE_MS)) continue;
                w.close();
                failed("no answer in " + awake / 1000 + " s", awake);
                return;
            }
            if (m == ended) { failed(lostCause ? "the TV woke up meanwhile" : "the TV hung up before answering", lostCause ? 0 : awake); return; }
            String ev = J.str(m, "event");
            JSONObject data = m.optJSONObject("data");
            if ("ms.channel.connect".equals(ev)) {
                accepted(w, data != null ? J.str(data, "token") : null, used[0].token, here[0], now() - t0);
                return;
            }
            if ("ms.channel.unauthorized".equals(ev) || "ms.channel.timeOut".equals(ev)) {
                w.close();
                saidNo(ev, awake, trusted);
                return;
            }
            if ("ms.error".equals(ev)) {
                w.close();
                failed("TV error: " + (data != null ? J.str(data, "message") : "?"), 0);
                return;
            }
        }
    }

    private void accepted(Ws w, String newToken, String usedToken, String myAddress, long tookMs) {
        String token = newToken != null ? newToken : usedToken;
        boolean changed = token != null && remember(token, myAddress);          // on disk before anything else
        // Some firmware ignores keys that arrive in the very first moment.
        try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        synchronized (conn) {
            refused = false; pairWithTokenFailed = false;
            tries = 0; strikes = 0; silent = 0; retryAt = 0;
            if (w.isOpen()) ws = w;
            conn.notifyAll();
        }
        journal.log("connected in " + tookMs + " ms" + (changed ? " (key for this Wi-Fi saved)" : ""));
    }

    /** The TV answered "no". Whether that means anything depends on whether a person can have been asked. */
    private void saidNo(String ev, long awake, boolean trusted) {
        synchronized (conn) {
            boolean popup = awake >= POPUP_MS || (awake >= 3_000 && ev.endsWith("unauthorized"));
            strikes++;
            if (popup || strikes >= (trusted ? STRIKES_TRUSTED : STRIKES_NEW)) refuse(ev + " after " + awake + " ms, " + strikes + "x");
            else later("TV said " + ev + " after " + awake + " ms (" + strikes + "x), trying again");
        }
    }

    /** No answer. That is a connection problem - unless it keeps happening with time for a popup to be up. */
    private void failed(String why, long awake) {
        synchronized (conn) {
            if (awake >= POPUP_MS && ++silent >= 2) refuse(why + ", again");
            else later(why);
        }
    }

    private void refuse(String why) {                         // holds conn
        refused = true; refusedAt = now();
        journal.log("NOT ACCEPTED: " + why);
    }

    private void later(String why) {                          // holds conn
        long wait = BACKOFF_MS[Math.min(tries, BACKOFF_MS.length - 1)];
        tries++;
        retryAt = now() + wait;
        if (tries <= 5 || tries % 10 == 0) journal.log(why + "; next try in " + wait + " ms");
    }

    /** This connection is over (reported by its reader, by a failed check, or by us). */
    private void lost(Ws w, String why) {
        if (w == null) return;
        boolean was;
        synchronized (conn) {
            was = ws == w;
            if (was) { ws = null; ime = false; nudge(); }
        }
        w.close();
        if (was) journal.log("link closed: " + why);
    }

    /** Anything the TV says besides connection matters. */
    private void heard(String ev, JSONObject msg) {
        if ("ms.remote.imeStart".equals(ev)) ime = true;          // the TV opened its own keyboard
        else if ("ms.remote.imeEnd".equals(ev)) ime = false;
        List<BlockingQueue<JSONObject>> qs = ev != null ? waiters.get(ev) : null;
        if (qs != null) for (BlockingQueue<JSONObject> q : qs) q.offer(msg);
    }

    private boolean asking() {                                // holds conn
        return connecting && pendingAwake > (trusted() ? ASK_TRUSTED_MS : ASK_UNTRUSTED_MS);
    }

    // ------------------------------------------------------------------ sending
    /** Waits until there is an accepted connection, or explains why there can't be one. */
    private Ws ready(long deadline, boolean evenInStandby) throws TvException {
        synchronized (conn) {
            int before = tries;
            while (true) {
                if (ws != null) return ws;
                if (cfgStr("ip") == null) throw new TvException(MSG_NO_TV);
                if (cfgStr("token") == null) throw new TvException(MSG_UNPAIRED, true);
                if (refused) throw new TvException(MSG_REFUSED, true);
                if (asking()) throw new TvException(MSG_ASKING, true);
                if (!connecting) {
                    if (!evenInStandby && infoMisses == 0 && info != null && !"on".equals(info.power) && now() - infoAt < 5_000)
                        throw new TvException(MSG_STANDBY);
                    if (infoMisses > 0 && tries > before) throw new TvException(unreachable());
                    if (tries == before || now() >= retryAt) begin(true);
                }
                long left = deadline - now();
                if (left <= 0) throw new TvException(infoMisses > 0 ? unreachable() : MSG_CONNECTING);
                try { conn.wait(Math.min(left, 150)); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new TvException(MSG_CONNECTING);
                }
            }
        }
    }

    private String unreachable() {
        return hooks.onWifi() ? "The TV doesn't answer. It may be off: tap Power to wake it."
                : "This phone isn't on Wi-Fi. Join the same Wi-Fi as the TV.";
    }

    private void send(JSONObject payload, boolean evenInStandby) throws TvException {
        long deadline = now() + PRESS_WAIT_MS;
        try {
            if (!lane.tryLock(PRESS_WAIT_MS + 500, TimeUnit.MILLISECONDS)) throw new TvException(MSG_CONNECTING);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TvException(MSG_CONNECTING);
        }
        try {
            for (int attempt = 0; attempt < 4; attempt++) {
                Ws w = ready(deadline, evenInStandby);
                boolean doubt;
                synchronized (conn) { doubt = suspect; }
                if ((doubt || w.quietFor() > CHECK_AFTER_MS) && !w.alive(PING_MS)) { lost(w, "dead when a button was pressed"); continue; }
                try {
                    w.send(payload.toString());
                    return;
                } catch (IOException | RuntimeException e) {
                    lost(w, "sending failed: " + e.getMessage());
                }
            }
            throw new TvException(unreachable());
        } finally {
            lane.unlock();
        }
    }

    // ------------------------------------------------------------------ commands
    /** A button press from the user. (Also tells the on-screen typist its place may be lost.) */
    public void key(String key) throws TvException {
        typer.noteManualKey(key);
        press(key);
    }

    private static JSONObject keyPayload(String key) throws TvException {
        if (key == null || !KEY_RE.matcher(key).matches()) throw new TvException("That button isn't supported.");
        return J.obj("method", "ms.remote.control", "params",
                J.obj("Cmd", "Click", "DataOfCmd", key, "Option", "false", "TypeOfRemote", "SendRemoteKey"));
    }

    @Override
    public void press(String key) throws TvException { send(keyPayload(key), false); }

    /** Put text into the text field that's focused on the TV (replaces what's there). */
    public void text(String s) throws TvException {
        if (s == null || s.length() > MAX_TEXT) throw new TvException("That's too long: at most " + MAX_TEXT + " characters.");
        send(J.obj("method", "ms.remote.control", "params",
                J.obj("Cmd", Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)), "DataOfCmd", "base64",
                        "Option", "false", "TypeOfRemote", "SendInputString")), false);
    }

    /** The Pair button: starts over, and is the only thing that asks the TV again right after a refusal. */
    public JSONObject pair() throws TvException {
        Ws w;
        synchronized (conn) { w = ws; }
        if (w != null && w.alive(PING_MS)) return J.obj("paired", true, "already", true);
        if (w != null) lost(w, "dead when Pair was tapped");
        Net.Info i = look(true);
        if (i == null) throw new TvException(cfgStr("ip") == null ? MSG_NO_TV : unreachable());
        if (!"on".equals(i.power)) throw new TvException(MSG_STANDBY);
        synchronized (conn) {
            // Try the saved token first (no popup if the TV still knows it); only if that failed, ask afresh.
            boolean useToken = cfgStr("token") != null && !pairWithTokenFailed;
            boolean joined = connecting;
            refused = false; tries = 0; strikes = 0; silent = 0; retryAt = 0;
            journal.log("Pair tapped" + (joined ? " (a request is already open)" : useToken ? "" : " (asking afresh)"));
            begin(useToken);
            patient = true;
            long end = now() + APPROVE_MS + 10_000;
            while (now() < end) {
                if (ws != null) return J.obj("paired", true);
                if (refused) { pairWithTokenFailed = useToken; throw new TvException(MSG_REFUSED, true); }
                if (!connecting) {
                    if (tries >= 4) throw new TvException("The TV isn't answering properly. Turn it off and on, then try again.");
                    if (now() >= retryAt) { begin(useToken); patient = true; }
                }
                try { conn.wait(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            throw new TvException(MSG_ASKING, true);
        }
    }

    // ------------------------------------------------------------------ power
    /** Toggle power. A live link is used as it is; only a TV that is really asleep gets the wake-up signal. */
    public JSONObject power() throws TvException {
        Ws w;
        synchronized (conn) {
            if (waking) return J.obj("sent", "wol", "waking", true);
            if (now() - lastPower < 1_200) return J.obj("sent", "ignored");     // a double tap must not undo itself
            lastPower = now();
            w = ws;
        }
        typer.noteManualKey("KEY_POWER");
        if (w != null && w.alive(PING_MS)) {
            press("KEY_POWER");
            journal.log("power key sent");
            synchronized (conn) { nudge(); }
            return J.obj("sent", "key");
        }
        if (w != null) lost(w, "dead when Power was tapped");
        Net.Info i = look(true);
        if (i != null && "on".equals(i.power)) {
            press("KEY_POWER");
            journal.log("power key sent");
            return J.obj("sent", "key");
        }
        if (cfgStr("ip") == null) throw new TvException(MSG_NO_TV);
        if (!hooks.onWifi()) throw new TvException(unreachable());
        if (i == null && cfgStr("mac") == null)
            throw new TvException("The TV is off and this phone doesn't know yet how to wake it. Turn it on once with its own button.");
        synchronized (conn) { waking = true; }
        journal.log("waking the TV (it was " + (i == null ? "off" : i.power) + ")");
        daemon("tv-wake", this::wake);
        return J.obj("sent", "wol", "waking", true);
    }

    /** Wake-up signals get lost on Wi-Fi, so repeat them until the TV answers "on". */
    private void wake() {
        long t0 = now();
        boolean keyTried = false, on = false;
        try {
            while (now() - t0 < WAKE_MS && !on) {
                String mac = cfgStr("mac");
                if (mac != null && now() - t0 < 12_000) try { Net.wakeOnLan(mac, cfgStr("ip")); } catch (IOException e) { journal.log("wake-up signal: " + e.getMessage()); }
                Net.Info i = look(false);
                on = i != null && "on".equals(i.power);
                if (!on && i != null && now() - t0 > 3_000 && !keyTried) {   // awake enough to talk, but the screen is off
                    keyTried = true;
                    try { send(keyPayload("KEY_POWER"), true); journal.log("power key sent to the sleeping TV"); }
                    catch (TvException e) { journal.log("power key to the sleeping TV: " + e.getMessage()); }
                }
                if (!on) Thread.sleep(900);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            journal.log("wake: " + e);
        } finally {
            synchronized (conn) {
                waking = false;
                startAfresh("TV woken");
                if (!on) {
                    notice = "The TV didn't wake up. Check that it has power, and that 'Power On with Mobile' is on in its network settings.";
                    noticeId++;
                }
                nudge();
            }
            journal.log(on ? "TV woke up after " + (now() - t0) / 1000 + " s" : "TV did not wake up");
        }
    }

    // ------------------------------------------------------------------ apps
    private Net.Resp appRest(String appId, String method, int timeoutMs) throws IOException {
        return Net.http("http://" + cfgStr("ip") + ":8001/api/v2/applications/" + appId, method, timeoutMs);
    }

    /** One of an app's flags, or null if the TV didn't answer (which is not the same as "no"). */
    private Boolean appFlag(String appId, String flag) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Net.Resp r = appRest(appId, "GET", 1_500);
                JSONObject o = J.parse(r.body);
                return r.code == 200 && o != null && o.optBoolean(flag, false);
            } catch (IOException | RuntimeException e) {
                // ask once more
            }
        }
        return null;
    }

    /** The TV's volume and whether it's muted, or nulls if this TV doesn't tell. A nicety: never an error. */
    public JSONObject volume() {
        String ip = cfgStr("ip");
        Object level = JSONObject.NULL, muted = JSONObject.NULL;
        if (ip != null) try {
            level = Integer.parseInt(Net.rendering(ip, "Volume", 1_200));
            String m = Net.rendering(ip, "Mute", 1_200);
            muted = m.equals("1") || m.equalsIgnoreCase("true");
        } catch (IOException | RuntimeException e) {
            // no such service, or the TV is busy: the screen just doesn't show a number
        }
        return J.obj("volume", level, "muted", muted);
    }

    public void launch(String appId) throws TvException {
        if (appId == null || !APP_ID_RE.matcher(appId).matches()) throw new TvException("That app can't be opened.");
        for (int attempt = 0; ; attempt++) {
            try {
                Net.Resp r = appRest(appId, "POST", 4_000);
                if (r.code == 200) return;
                throw new TvException(r.code == 404 ? "That app isn't installed on the TV." : "The TV couldn't open that app (code " + r.code + ").");
            } catch (IOException | RuntimeException e) {
                if (attempt > 0) throw new TvException(unreachable());
            }
        }
    }

    @Override
    public boolean appVisible(String appId) throws TvException {
        // Couch TV is sideloaded and the TV never reports it as visible, and Hotstar's id isn't known. The best
        // available test for those is that no app the TV does report is in front.
        if (Typer.HOTSTAR_ID.equals(appId)) return liveApp() == null;
        Boolean yes = COUCH_ID.equals(appId) ? appFlag(appId, "running") : appFlag(appId, "visible");
        if (yes == null) throw new TvException("The TV didn't answer. Check the highlight, then tap Start.");
        return yes && (!COUCH_ID.equals(appId) || liveApp() == null);
    }

    /** Installed apps, remembered for 10 minutes (they rarely change and listing them is slow). */
    public JSONArray apps(boolean force) throws TvException {
        synchronized (appsLock) {
            if (!force && appsCache != null && now() - appsAt < 600_000) return appsCache;
            JSONArray out = new JSONArray();
            // Ask the TV for its list, unless this TV is known not to answer that (some models never do).
            if (cfgStr("noAppList") == null) {
                BlockingQueue<JSONObject> q = new LinkedBlockingQueue<>();
                List<BlockingQueue<JSONObject>> list = waiters.computeIfAbsent("ed.installedApp.get", k -> new CopyOnWriteArrayList<>());
                list.add(q);
                try {
                    send(J.obj("method", "ms.channel.emit", "params", J.obj("event", "ed.installedApp.get", "to", "host")), false);
                    JSONObject msg = q.poll(1_500, TimeUnit.MILLISECONDS);
                    JSONObject data = msg != null ? msg.optJSONObject("data") : null;
                    JSONArray arr = data != null ? data.optJSONArray("data") : null;
                    for (int i = 0; arr != null && i < arr.length(); i++) {
                        JSONObject a = arr.optJSONObject(i);
                        if (J.str(a, "appId") != null && J.str(a, "name") != null)
                            out.put(J.obj("id", J.str(a, "appId"), "name", J.str(a, "name")));
                    }
                    if (out.length() == 0) { put("noAppList", "1"); save(); }
                } catch (TvException e) {
                    // not connected right now: says nothing about this TV model
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    list.remove(q);
                }
            }
            if (out.length() == 0) {
                int unanswered = 0;
                for (Map.Entry<String, String> e : KNOWN_APPS.entrySet()) {
                    try {
                        if (appRest(e.getValue(), "GET", 1_500).code == 200) out.put(J.obj("id", e.getValue(), "name", e.getKey()));
                    } catch (IOException | RuntimeException ex) {
                        if (++unanswered >= 2) break;               // the TV is gone; don't wait for every app
                    }
                }
                if (unanswered > 0) {
                    if (appsCache != null) return appsCache;        // an older full list beats a new partial one
                    if (out.length() == 0) throw new TvException(unreachable());
                    return out;
                }
            }
            if (out.length() > 0) { appsCache = out; appsAt = now(); }
            return out;
        }
    }

    /** Name of the known app on the TV screen, or null. A missed reply keeps the last answer. */
    private String liveApp() {
        String last = liveApp;
        if (last != null && Boolean.TRUE.equals(appFlag(KNOWN_APPS.get(last), "visible"))) return last;
        for (String name : new String[]{"YouTube", "Prime Video", "Netflix", "Apple TV"}) {
            if (name.equals(last)) continue;
            Boolean on = appFlag(KNOWN_APPS.get(name), "visible");
            if (on == null) return last;                      // a missed reply must not look like "the app was closed"
            if (on) return liveApp = name;
        }
        return liveApp = null;
    }

    // ------------------------------------------------------------------ settings screen
    /** Point the remote at a different address. */
    public JSONObject setIp(String ip) throws TvException {
        String wrong = "That doesn't look like an address, e.g. 192.168.1.2";
        if (ip == null || !ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) throw new TvException(wrong);
        for (String part : ip.split("\\.")) if (Integer.parseInt(part) > 255) throw new TvException(wrong);
        Net.Info i = Net.describe(ip, 2_500);
        if (i == null) throw new TvException("No Samsung TV answered at " + ip + ". Is it on, and on this Wi-Fi?");
        String udn = cfgStr("udn");
        if (udn != null && i.udn != null && !udn.equals(i.udn))
            synchronized (cfg) { cfg.remove("accepted"); cfg.remove("keys"); cfg.remove("noAppList"); }     // a different TV: nothing is known about it
        remember(i);
        journal.log("address set by hand");
        Ws old;
        synchronized (conn) {
            old = ws;
            info = i; infoAt = now(); infoMisses = 0;
            refused = false;
            startAfresh("address changed");
        }
        synchronized (appsLock) { appsCache = null; }
        lost(old, "address changed");
        synchronized (conn) { nudge(); }
        return new JSONObject();
    }

    public JSONArray discover() {
        hooks.beforeDiscover();
        try {
            JSONArray a = new JSONArray();
            for (Net.Info i : Net.discover(3_000)) a.put(i.toJson().put("mine", i.udn != null && i.udn.equals(cfgStr("udn"))));
            return a;
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        } finally {
            hooks.afterDiscover();
        }
    }

    // ------------------------------------------------------------------ what the screen shows
    /** A snapshot. Costs no network traffic unless withApp is set (the Type tab needs to know what's on the TV). */
    public JSONObject status(boolean withApp) {
        String state, power, name, model, note;
        boolean linked, reachable, wakingNow, elsewhere;
        int noteId;
        synchronized (conn) {
            linked = ws != null;
            wakingNow = waking;
            boolean answered = info != null && infoMisses == 0;
            reachable = linked || (answered && now() - infoAt < 15_000);
            boolean asleep = answered && !"on".equals(info.power);
            power = info != null && reachable ? info.power : null;
            name = info != null && info.name != null ? info.name : cfgStr("name");
            model = info != null ? info.model : null;
            note = notice; noteId = noticeId;
            elsewhere = address != null && !trusted() && cfgStr("accepted") != null;     // allowed before, but not on this Wi-Fi
            state = waking ? "waking"
                    : asleep ? "standby"
                    : linked ? "ready"
                    : cfgStr("ip") == null ? (discovering ? "searching" : "no-tv")
                    : infoMisses >= 2 ? (hooks.onWifi() ? "offline" : "no-wifi")
                    : cfgStr("token") == null ? "unpaired"
                    : refused ? "refused"
                    : asking() ? "asking"
                    : "connecting";
        }
        String app = null;
        JSONArray maybe = new JSONArray();
        if (withApp && state.equals("ready")) {
            app = liveApp();
            if (app == null) {                                // apps the TV can't report: the person picks one
                if (Boolean.TRUE.equals(appFlag(COUCH_ID, "running"))) maybe.put("Couch TV");
                maybe.put("Hotstar");
            }
        }
        String auth = state.equals("asking") ? "waiting" : state.equals("refused") || state.equals("unpaired") ? state : "ok";
        return J.obj(
                "state", state, "auth", auth, "connected", linked, "reachable", reachable, "waking", wakingNow,
                "paired", cfgStr("token") != null, "known", trusted(), "new_wifi", elsewhere,
                "power", orNull(power), "name", orNull(name), "model", orNull(model), "ip", orNull(cfgStr("ip")),
                "keyboard", ime, "withApp", withApp, "app", orNull(app), "maybe", maybe,
                "notice", orNull(note), "notice_id", noteId, "typing", typer.status());
    }

    private static Object orNull(String s) { return s != null ? s : JSONObject.NULL; }
}
