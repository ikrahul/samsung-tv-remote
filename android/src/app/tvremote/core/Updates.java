package app.tvremote.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Finds and downloads new versions from the project's GitHub releases. No Android dependencies.
 *
 * This is the app's only contact with the internet. It sends nothing about the phone, the TV or the person: one plain
 * request for the latest release, and one for its file.
 */
public final class Updates {
    public static final String REPO = "ikrahul/samsung-tv-remote";
    public static final String PAGE = "https://github.com/" + REPO;
    private static final String LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String FILES = PAGE + "/releases/download/";
    private static final long MAX_BYTES = 50L << 20;
    private static final int TRIES = 4;
    private static final long PAUSE_MS = 700;

    /** Opens connections; the app routes them over a network that has internet. */
    public interface Web { HttpURLConnection open(URL url) throws IOException; }
    public interface Progress { void at(int percent); }

    /** A published version. */
    public static final class Release {
        public final String version, notes, url, sha256;
        public final long size;
        Release(String version, String notes, String url, String sha256, long size) {
            this.version = version; this.notes = notes; this.url = url; this.sha256 = sha256; this.size = size;
        }
    }

    private final Web web;
    private final String latest, files;

    public Updates(Web web) { this(web, LATEST, FILES); }

    /** For tests: another place to look. */
    public Updates(Web web, String latest, String files) { this.web = web; this.latest = latest; this.files = files; }

    private interface Attempt<T> { T run() throws IOException; }

    /** GitHub serves files from several addresses, and on some networks one of them can't be reached: try more than once. */
    private static <T> T persist(Attempt<T> a) throws IOException {
        for (int i = 1; ; i++) {
            try {
                return a.run();
            } catch (Unusable e) {
                throw e;                                        // asking again won't change that
            } catch (IOException e) {
                if (i >= TRIES) throw e;
                try { Thread.sleep(PAUSE_MS * i); } catch (InterruptedException x) { Thread.currentThread().interrupt(); throw e; }
            }
        }
    }

    /** The answer arrived, but it's not something to install. */
    private static final class Unusable extends IOException {
        Unusable(String why) { super(why); }
    }

    /** The latest release if it's newer than `current`, else null. */
    public Release check(String current) throws IOException { return persist(() -> checkOnce(current)); }

    private Release checkOnce(String current) throws IOException {
        HttpURLConnection c = open(latest);
        try {
            c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            if (code == 404) return null;                       // nothing released yet
            if (code != 200) throw new IOException("GitHub answered " + code);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    bo.write(b, 0, n);
                    if (bo.size() > 1 << 20) throw new IOException("answer too long");
                }
            }
            Release r = parse(J.parse(new String(bo.toByteArray(), StandardCharsets.UTF_8)));
            return r != null && newer(r.version, current) ? r : null;
        } finally {
            c.disconnect();
        }
    }

    /** The release's version and APK, or null if there's no usable one. */
    private Release parse(JSONObject o) throws IOException {
        if (o == null) throw new IOException("unreadable answer");
        String tag = J.str(o, "tag_name");
        JSONArray assets = o.optJSONArray("assets");
        if (tag == null || assets == null || o.optBoolean("draft") || o.optBoolean("prerelease")) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            String name = J.str(a, "name"), url = J.str(a, "browser_download_url"), digest = J.str(a, "digest");
            if (name == null || url == null || !name.toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
            if (!url.startsWith(files)) throw new Unusable("the file isn't in this project's releases");
            long size = a.optLong("size", -1);
            if (size <= 0 || size > MAX_BYTES) throw new Unusable("implausible file size");
            String sha = digest != null && digest.startsWith("sha256:") ? digest.substring(7).toLowerCase(Locale.ROOT) : null;
            String notes = J.str(o, "body");
            return new Release(tag.replaceFirst("^[vV]", ""), notes == null ? "" : notes, url, sha, size);
        }
        return null;
    }

    /** Is version a later than version b? "2.10" is later than "2.9"; anything that isn't a version never is. */
    public static boolean newer(String a, String b) {
        int[] x = numbers(a), y = numbers(b);
        if (x == null || y == null) return false;
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? x[i] : 0, q = i < y.length ? y[i] : 0;
            if (p != q) return p > q;
        }
        return false;
    }

    private static int[] numbers(String v) {
        if (v == null || !v.matches("\\d{1,6}(\\.\\d{1,6}){0,3}")) return null;
        String[] parts = v.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = Integer.parseInt(parts[i]);
        return out;
    }

    /** Downloads the release's file. `to` only exists afterwards if the file is complete and is the published one. */
    public void download(Release r, File to, Progress progress) throws IOException {
        persist(() -> { downloadOnce(r, to, progress); return null; });
    }

    private void downloadOnce(Release r, File to, Progress progress) throws IOException {
        File part = new File(to.getPath() + ".part");
        HttpURLConnection c = open(r.url);
        try {
            if (c.getResponseCode() != 200) throw new IOException("the download answered " + c.getResponseCode());
            MessageDigest sha;
            try { sha = MessageDigest.getInstance("SHA-256"); } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
            long got = 0;
            int shown = -1;
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) {
                    got += n;
                    if (got > r.size) throw new Unusable("the file is longer than announced");
                    out.write(b, 0, n);
                    sha.update(b, 0, n);
                    int percent = (int) (got * 100 / r.size);
                    if (percent != shown) progress.at(shown = percent);
                }
                out.getFD().sync();
            }
            if (got != r.size) throw new IOException("the download was cut short");
            StringBuilder hex = new StringBuilder();
            for (byte x : sha.digest()) hex.append(String.format("%02x", x));
            if (r.sha256 != null && !r.sha256.contentEquals(hex)) throw new Unusable("the file doesn't match its checksum");
            if (to.exists() && !to.delete() || !part.renameTo(to)) throw new IOException("can't store the file");
        } finally {
            c.disconnect();
            if (part.exists() && !part.delete()) part.deleteOnExit();
        }
    }

    private HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = web.open(new URL(url));
        c.setConnectTimeout(5_000);              // per address: a dead one shouldn't hold things up for long
        c.setReadTimeout(20_000);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", "samsung-tv-remote");   // GitHub wants a name; it's the same for everyone
        return c;
    }
}
