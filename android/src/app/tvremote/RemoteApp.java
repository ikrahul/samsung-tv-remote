package app.tvremote;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import app.tvremote.core.Api;
import app.tvremote.core.Journal;
import app.tvremote.core.Presses;
import app.tvremote.core.Tv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Holds the one connection to the TV for as long as the app's process lives. The screen comes and goes (Android
 * may recreate it at any time); this doesn't, so there can never be two connections competing for the TV.
 */
public class RemoteApp extends Application {
    Journal journal;
    volatile Tv tv;
    Api api;
    SharedPreferences prefs;
    /** Everything that isn't a button press. */
    final ExecutorService pool = Executors.newCachedThreadPool();
    /** Button presses and typing, one at a time in the order they were made. */
    Presses presses;
    Updater updater;

    private WifiManager.MulticastLock multicastLock;
    private ConnectivityManager cm;
    private volatile Network wifi;

    @Override
    public void onCreate() {
        super.onCreate();
        journal = new Journal(new File(getFilesDir(), "connection.log"));
        final Thread.UncaughtExceptionHandler next = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            StackTraceElement[] at = e.getStackTrace();
            journal.log("CRASH in " + t.getName() + ": " + e + (at.length > 0 ? " at " + at[0] : ""));
            if (next != null) next.uncaughtException(t, e);
        });
        prefs = getSharedPreferences("tvremote", MODE_PRIVATE);
        cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        watchWifi();

        // The TV's address and pairing token live in preferences. What the app shipped with (made at build time, so
        // a family member's phone is already set up) fills in anything that's missing or damaged.
        tv = new Tv(new Tv.Store() {
            @Override public String load() {
                try { return prefs.getString("cfg", null); } catch (ClassCastException e) { return null; }
            }
            @Override public String defaults() { return readAsset("tv_defaults.json"); }
            // commit(), not apply(): the pairing token must be on disk even if the app is swiped away a moment later
            @Override public boolean save(String json) { return prefs.edit().putString("cfg", json).commit(); }
        }, new Tv.Hooks() {
            @Override public void beforeDiscover() { setMulticast(true); }
            @Override public void afterDiscover() { setMulticast(false); }
            @Override public boolean onWifi() { return hasLan(); }
            @Override public String band() { return wifiBand(); }
            @Override public java.net.Socket socket() { return new java.net.Socket(); }     // follows bind()
        }, journal);
        api = new Api(tv);
        presses = new Presses(api);
        String version = "?";
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignore) { /* only for the log */ }
        updater = new Updater(this, version);
        journal.log("app " + version + " on " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ", Android " + android.os.Build.VERSION.RELEASE);
    }

    // ---------------------------------------------------------------- network
    /** Follows the Wi-Fi: tells the core when it changes, and keeps the app's traffic on it. */
    private void watchWifi() {
        if (cm == null) return;
        try {
            NetworkRequest lan = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();   // Wi-Fi without internet is fine too
            cm.registerNetworkCallback(lan, new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) {
                    boolean first = wifi == null && tv == null;
                    wifi = n;
                    bind(n);
                    if (!first) changed("Wi-Fi available");
                }
                @Override public void onLost(Network n) {
                    if (!n.equals(wifi)) return;
                    wifi = null;
                    bind(null);
                    changed("Wi-Fi lost");
                }
            });
        } catch (RuntimeException e) {               // some phones limit the number of listeners; the remote works without
            journal.log("can't watch the Wi-Fi: " + e);
        }
    }

    private void changed(String what) {
        Tv t = tv;
        if (t != null) t.networkChanged(what);
    }

    /**
     * Without this, Android may send the app's traffic over mobile data when the Wi-Fi has no (working) internet,
     * and the TV is then unreachable. With a VPN active the system's own routing is left alone.
     */
    private void bind(Network n) {
        try {
            Network active = cm.getActiveNetwork();
            NetworkCapabilities c = active == null ? null : cm.getNetworkCapabilities(active);
            boolean vpn = c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
            cm.bindProcessToNetwork(vpn ? null : n);
        } catch (RuntimeException e) {
            journal.log("network binding: " + e);
        }
    }

    /** False only if the phone is certainly not on a network the TV could be on. */
    private boolean hasLan() {
        if (wifi != null || cm == null) return true;
        try {
            Network active = cm.getActiveNetwork();
            NetworkCapabilities c = active == null ? null : cm.getNetworkCapabilities(active);
            if (c == null) return false;
            return c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** "2", "5" or "6" GHz. Android gives this without the location permission that the Wi-Fi's name would need. */
    private String wifiBand() {
        Network n = wifi;
        if (n == null || cm == null) return null;
        try {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            int mhz = c != null && c.getTransportInfo() instanceof WifiInfo ? ((WifiInfo) c.getTransportInfo()).getFrequency() : 0;
            return mhz < 2_000 ? null : mhz < 3_000 ? "2" : mhz < 5_925 ? "5" : "6";
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- helpers
    private synchronized void setMulticast(boolean on) {
        try {
            if (multicastLock == null) {
                WifiManager wm = (WifiManager) getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                multicastLock = wm.createMulticastLock("tvremote");
                multicastLock.setReferenceCounted(true);          // two searches may overlap
            }
            if (on) multicastLock.acquire();
            else if (multicastLock.isHeld()) multicastLock.release();
        } catch (RuntimeException e) {
            journal.log("multicast lock: " + e);                  // the search then falls back to scanning
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;     // nothing bundled: the app will look for the TV on first start
        }
    }
}
