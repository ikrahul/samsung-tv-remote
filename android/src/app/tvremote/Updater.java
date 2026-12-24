package app.tvremote;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import app.tvremote.core.Updates;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

/**
 * Keeps the app up to date from the project's GitHub releases.
 *
 * With "Update automatically" on, it looks for a new version when the app is opened (at most every few hours), downloads it,
 * and installs it once the app has left the screen, so the remote never closes under someone's finger. Android wants the
 * person's permission once ("install unknown apps"); from Android 12 on, later updates then install without a question.
 * Android itself only accepts an update signed with the same key as the installed app.
 */
final class Updater {
    private static final long LOOK_EVERY_MS = 6 * 3_600_000L;
    private static final long AWAY_MS = 3_000;               // off the screen this long before installing

    private final RemoteApp app;
    private final Updates updates;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String current;

    // guarded by this
    private String state = "idle";                           // idle, checking, downloading, ready, installing, error
    private String error = "";
    private Updates.Release release;
    private int percent;
    private boolean busy, installWhenAllowed;

    private volatile MainActivity screen;                    // non-null while the app is on screen
    private Intent confirm;                                  // Android's own "install this?" question, waiting to be shown

    Updater(RemoteApp app, String current) {
        this.app = app;
        this.current = current;
        this.updates = new Updates(this::open);
        String before = app.prefs.getString("version", null);
        if (!current.equals(before)) app.prefs.edit().putString("version", current).putString("updatedFrom", before == null ? "" : before).apply();
        app.pool.execute(() -> { File f = file(); if (f.exists() && !usable(f)) f.delete(); });   // left over from the last update
    }

    /** Over whichever network has internet: the rest of the app is tied to the Wi-Fi, which may not have any. */
    private HttpURLConnection open(URL url) throws IOException {
        ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network n = cm == null ? null : cm.getActiveNetwork();
        return (HttpURLConnection) (n != null ? n.openConnection(url) : url.openConnection());
    }

    private File file() { return new File(app.getCacheDir(), "update.apk"); }

    boolean automatic() { return app.prefs.getBoolean("autoUpdate", true); }

    void setAutomatic(boolean on) {
        app.prefs.edit().putBoolean("autoUpdate", on).apply();
        if (on) look(false); else tell();
    }

    // ---------------------------------------------------------------- called by the screen
    void onScreen(MainActivity a) {
        screen = a;
        main.removeCallbacks(installAway);
        Intent question;
        boolean go;
        synchronized (this) {
            question = confirm;
            confirm = null;
            go = installWhenAllowed && mayInstall();         // back from Android's settings with the permission given
            if (go) installWhenAllowed = false;
        }
        if (question != null) show(question);
        else if (go) install();
        else if (automatic() && System.currentTimeMillis() - app.prefs.getLong("lookedAt", 0) > LOOK_EVERY_MS) look(false);
    }

    void offScreen() {
        screen = null;
        if (automatic() && silent()) main.postDelayed(installAway, AWAY_MS);
    }

    private final Runnable installAway = () -> {
        boolean ready;
        synchronized (this) { ready = state.equals("ready"); }
        if (ready && screen == null) install();
    };

    private boolean mayInstall() { return app.getPackageManager().canRequestPackageInstalls(); }

    /** Can an update go in without asking? */
    private boolean silent() { return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && mayInstall(); }

    // ---------------------------------------------------------------- looking and downloading
    /** Looks for a new version and downloads it. byHand: the person asked, so say what came of it. */
    void look(boolean byHand) {
        synchronized (this) {
            if (busy) return;
            busy = true;
            error = "";
            state = "checking";
        }
        tell();
        app.pool.execute(() -> {
            String end = "idle", why = "";
            try {
                Updates.Release r = updates.check(current);
                if (r == null) app.prefs.edit().putLong("lookedAt", System.currentTimeMillis()).apply();   // with one waiting, keep at it
                if (r != null) {
                    synchronized (this) { release = r; percent = 0; state = "downloading"; }
                    tell();
                    File f = file();
                    updates.download(r, f, p -> { synchronized (this) { percent = p; } if (p % 5 == 0) tell(); });
                    if (!usable(f)) { f.delete(); throw new IOException("the file isn't a newer version of this app"); }
                    app.journal.log("update " + r.version + " downloaded");
                    end = "ready";
                }
            } catch (IOException | RuntimeException e) {
                app.journal.log("update: " + e);
                if (byHand) { end = "error"; why = "Couldn't get the update. Is the internet working?"; }
            }
            synchronized (this) { state = end; error = why; busy = false; }
            tell();
            if (end.equals("ready") && screen == null && automatic() && silent()) main.postDelayed(installAway, AWAY_MS);
        });
    }

    /** Is this file a later version of this very app, signed by the same key? */
    private boolean usable(File f) {
        try {
            PackageManager pm = app.getPackageManager();
            PackageInfo it = pm.getPackageArchiveInfo(f.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
            PackageInfo me = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            if (it == null || !me.packageName.equals(it.packageName) || it.getLongVersionCode() <= me.getLongVersionCode()) return false;
            Signature[] a = it.signingInfo == null ? null : it.signingInfo.getApkContentsSigners(), b = me.signingInfo == null ? null : me.signingInfo.getApkContentsSigners();
            return a != null && b != null && Arrays.equals(a, b);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- installing
    /** The Update button. */
    void installNow() {
        boolean ready;
        synchronized (this) { ready = state.equals("ready"); }
        if (!ready) { look(true); return; }
        if (mayInstall()) { install(); return; }
        synchronized (this) { installWhenAllowed = true; }
        show(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.getPackageName())));
    }

    private void install() {
        synchronized (this) {
            if (busy || !state.equals("ready")) return;
            busy = true;
            state = "installing";
        }
        tell();
        app.pool.execute(() -> {
            PackageInstaller installer = app.getPackageManager().getPackageInstaller();
            int id = -1;
            try {
                File f = file();
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                p.setAppPackageName(app.getPackageName());
                p.setSize(f.length());
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                id = installer.createSession(p);
                try (PackageInstaller.Session s = installer.openSession(id)) {
                    try (InputStream in = new FileInputStream(f); OutputStream out = s.openWrite("app", 0, f.length())) {
                        byte[] b = new byte[65536];
                        int n;
                        while ((n = in.read(b)) > 0) out.write(b, 0, n);
                        s.fsync(out);
                    }
                    app.journal.log("installing the update");
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0);
                    s.commit(PendingIntent.getBroadcast(app, id, new Intent(app, Result.class), flags).getIntentSender());
                }
            } catch (IOException | RuntimeException e) {
                if (id >= 0) try { installer.abandonSession(id); } catch (RuntimeException ignore) { /* already gone */ }
                failed(String.valueOf(e));
            }
        });
    }

    private void failed(String why) {
        app.journal.log("update not installed: " + why);
        synchronized (this) { busy = false; state = file().exists() ? "ready" : "idle"; error = "Android didn't install the update."; }
        tell();
    }

    /** Android's answer to an installation. (After a successful one this process is already gone.) */
    public static final class Result extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            Updater u = ((RemoteApp) c.getApplicationContext()).updater;
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent q = i.getParcelableExtra(Intent.EXTRA_INTENT);
                synchronized (u) { u.busy = false; u.state = "ready"; }
                if (q == null) return;
                if (u.screen != null) u.show(q); else synchronized (u) { u.confirm = q; }     // ask at the next visit
                u.tell();
            } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                synchronized (u) { u.busy = false; u.state = "ready"; }                         // the person said no
                u.tell();
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                u.failed(status + " " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            }
        }
    }

    private void show(Intent i) {
        MainActivity a = screen;
        if (a == null) return;
        a.runOnUiThread(() -> {
            try { a.startActivity(i); } catch (RuntimeException e) { app.journal.log("can't open " + i.getAction() + ": " + e); }
        });
    }

    // ---------------------------------------------------------------- what the page shows
    synchronized String status() {
        try {
            return new JSONObject().put("state", state).put("current", current).put("version", release == null ? JSONObject.NULL : release.version)
                    .put("notes", release == null ? "" : release.notes).put("percent", percent).put("error", error)
                    .put("auto", automatic()).put("allowed", mayInstall()).put("silent", silent())
                    .put("from", app.prefs.getString("updatedFrom", "")).toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** The page has told the person about the update that was just installed. */
    void seen() { app.prefs.edit().remove("updatedFrom").apply(); }

    private void tell() {
        MainActivity a = screen;
        if (a != null) a.js("window.__tvUpdate && window.__tvUpdate()");
    }
}
