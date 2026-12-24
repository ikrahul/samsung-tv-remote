package app.tvremote;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import app.tvremote.core.Presses;
import app.tvremote.core.Updates;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A full-screen WebView showing the remote page (assets/index.html). The page talks to the TV through the
 * {@code TVNative} bridge below, which uses the connection held by {@link RemoteApp}. No server, no internet.
 */
public class MainActivity extends Activity {
    private static final int BLACK = 0xFF000000;

    private RemoteApp app;
    private FrameLayout root;
    private WebView web;
    private boolean pageReady;
    private volatile boolean volumeKeys = true;
    private final AtomicBoolean volumeBusy = new AtomicBoolean();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (RemoteApp) getApplication();
        volumeKeys = app.prefs.getBoolean("volkeys", true);

        root = new FrameLayout(this);
        setContentView(root);

        // Draw edge to edge but keep the page clear of the system bars, the camera cut-out and the keyboard.
        getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        paintBars(app.prefs.getBoolean("lightBars", false), app.prefs.getInt("bg", BLACK));   // as the chosen look last had it
        showPage();
    }

    /** The colour around the page, with dark or light clock and icons on it. */
    private void paintBars(boolean light, int color) {
        root.setBackgroundColor(color);
        if (web != null) web.setBackgroundColor(color);
        WindowInsetsController wic = getWindow().getInsetsController();
        int both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (wic != null) wic.setSystemBarsAppearance(light ? both : 0, both);
    }

    private static boolean isNight(Configuration c) {
        return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /** The phone switched between light and dark while the app was open. */
    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        js("window.__tvTheme && window.__tvTheme()");
    }

    private void showPage() {
        pageReady = false;
        web = new WebView(this);
        web.setBackgroundColor(app.prefs.getInt("bg", BLACK));
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // remembers the selected tab
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setTextZoom(Math.min(s.getTextZoom(), 115));   // follows the phone's text size, up to where keys would be pushed off the screen
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setLongClickable(false);
        web.setOnLongClickListener(v -> true);  // no text-selection popups on the buttons
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;                    // the remote never navigates away from its own page
            }
            @Override public void onPageFinished(WebView view, String url) { pageReady = true; }
            /** Android may kill the page's process to free memory. Without this the whole app would close. */
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                app.journal.log("the page was " + (detail.didCrash() ? "lost to a crash" : "closed by Android") + ", reloading it");
                if (view == web) {
                    dropPage();
                    if (!isFinishing() && !isDestroyed()) showPage();
                }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "TVNative");
        web.loadUrl("file:///android_asset/index.html");
    }

    private void dropPage() {
        WebView old = web;
        web = null;
        pageReady = false;
        if (old == null) return;
        root.removeView(old);
        old.removeJavascriptInterface("TVNative");
        old.destroy();
    }

    /** Runs a line of the page's script, if there is a page. */
    void js(final String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    // ---------------------------------------------------------------- lifecycle
    @Override
    protected void onStart() {
        super.onStart();
        app.tv.foreground();
        app.updater.onScreen(this);
        if (web != null) web.onResume();
        if (pageReady) js("window.__tvWake && window.__tvWake()");
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (web != null) web.onPause();
        if (!isChangingConfigurations()) {
            app.tv.background();
            app.updater.offScreen();
        }
    }

    @Override
    protected void onDestroy() {
        dropPage();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- bridge used by the page
    public final class Bridge {
        /** The page's api(): run one call off the main thread and hand the JSON result back to the page. */
        @JavascriptInterface
        public void call(final int id, final String method, final String path, final String body) {
            final Presses.Reply reply = out -> js("window.__tvDone && window.__tvDone(" + id + "," + JSONObject.quote(out) + ")");
            try {
                if (Presses.covers(path)) app.presses.add(method, path, body, reply);      // these keep their order
                else app.pool.execute(() -> reply.done(app.api.handle(method, path, body)));
            } catch (RuntimeException | OutOfMemoryError e) {                             // no thread to run it on
                app.journal.log(path + ": " + e);
                reply.done("{\"ok\":false,\"error\":\"Something went wrong. Try again.\"}");
            }
        }

        @JavascriptInterface
        public void haptic(final int ms) {
            runOnUiThread(() -> {
                if (web != null) web.performHapticFeedback(ms >= 20 ? HapticFeedbackConstants.LONG_PRESS : HapticFeedbackConstants.KEYBOARD_TAP);
            });
        }

        @JavascriptInterface public boolean getVolumeKeys() { return volumeKeys; }

        @JavascriptInterface
        public void setVolumeKeys(boolean on) {
            volumeKeys = on;
            app.prefs.edit().putBoolean("volkeys", on).apply();
        }

        /** The chosen look, as the page wrote it. Kept with the app's settings, so clearing the cache doesn't lose it. */
        @JavascriptInterface public String getLook() { return app.prefs.getString("look", ""); }

        @JavascriptInterface
        public void setLook(String json) {
            if (json != null && json.length() < 1000) app.prefs.edit().putString("look", json).apply();
        }

        @JavascriptInterface public boolean isDark() { return isNight(getResources().getConfiguration()); }

        @JavascriptInterface
        public void setBars(final boolean light, String color) {
            final int c;
            try { c = Color.parseColor(color); } catch (RuntimeException e) { return; }
            app.prefs.edit().putBoolean("lightBars", light).putInt("bg", c).apply();
            runOnUiThread(() -> paintBars(light, c));
        }

        @JavascriptInterface
        public String version() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        // ---- updates and the project's page
        @JavascriptInterface public String update() { return app.updater.status(); }
        @JavascriptInterface public void updateLook() { app.updater.look(true); }
        @JavascriptInterface public void updateInstall() { app.updater.installNow(); }
        @JavascriptInterface public void updateAuto(boolean on) { app.updater.setAutomatic(on); }
        @JavascriptInterface public void updateSeen() { app.updater.seen(); }

        /** Opens the project's page in the browser. Takes no address, so the page can't send anyone elsewhere. */
        @JavascriptInterface
        public void openProject() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Updates.PAGE))); }
                catch (RuntimeException e) { app.journal.log("no browser: " + e); }
            });
        }

        /** Opens Android's share menu with some text (the connection log). */
        @JavascriptInterface
        public void share(final String title, final String text) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, text);
                    startActivity(Intent.createChooser(i, title));
                } catch (RuntimeException e) {
                    app.journal.log("share: " + e);
                }
            });
        }
    }

    // ---------------------------------------------------------------- hardware keys
    private static boolean isVolumeKey(int code) {
        return code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN;
    }

    /** While the app is open, the phone's volume buttons change the TV volume (can be turned off in settings). */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (volumeKeys && isVolumeKey(keyCode)) {
            final String key = keyCode == KeyEvent.KEYCODE_VOLUME_UP ? "KEY_VOLUP" : "KEY_VOLDOWN";
            final boolean first = event.getRepeatCount() == 0;
            if (volumeBusy.compareAndSet(false, true)) {     // holding the button repeats, but never piles up
                app.presses.add("POST", "/api/key", "{\"key\":\"" + key + "\"}", out -> {
                    volumeBusy.set(false);
                    if (first && !out.contains("\"ok\":true")) js("window.__tvNote && window.__tvNote(" + JSONObject.quote(out) + ")");
                });
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (volumeKeys && isVolumeKey(keyCode)) return true;
        return super.onKeyUp(keyCode, event);
    }

    /** Back closes the settings sheet / returns to the Remote tab first; only then does it leave the app. */
    @Override
    public void onBackPressed() {
        if (web == null || !pageReady) { super.onBackPressed(); return; }
        web.evaluateJavascript("window.__tvBack ? window.__tvBack() : false", value -> {
            if (!"true".equals(value) && !isFinishing()) MainActivity.super.onBackPressed();
        });
    }
}
