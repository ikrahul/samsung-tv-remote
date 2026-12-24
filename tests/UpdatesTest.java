package app.tvremote.core;

import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;

/** Finding and downloading updates, against a pretend GitHub on localhost. */
public class UpdatesTest {
    static boolean failed;
    static String answer = "";
    static int code = 200, hiccups;
    static byte[] file = new byte[200_000];

    static void check(String name, boolean ok) {
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + name);
        if (!ok) failed = true;
    }

    static String release(String tag, String name, String url, long size, String digest, String more) {
        return "{\"tag_name\":\"" + tag + "\",\"body\":\"What's new\"" + more + ",\"assets\":[{\"name\":\"notes.txt\",\"browser_download_url\":\"" + url + "\",\"size\":3},"
                + "{\"name\":\"" + name + "\",\"browser_download_url\":\"" + url + "\",\"size\":" + size + (digest == null ? "" : ",\"digest\":\"sha256:" + digest + "\"") + "}]}";
    }

    interface Risky { void run() throws IOException; }

    static boolean refuses(Risky r) {
        try { r.run(); return false; } catch (IOException e) { return true; }
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < file.length; i++) file[i] = (byte) (i * 31);
        StringBuilder sha = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(file)) sha.append(String.format("%02x", b));
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/latest", ex -> {
            byte[] b = answer.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.createContext("/files/", ex -> {
            if (hiccups > 0) { hiccups--; ex.sendResponseHeaders(200, file.length); ex.getResponseBody().write(file, 0, 5000); ex.close(); return; }
            ex.sendResponseHeaders(200, file.length);
            ex.getResponseBody().write(file);
            ex.close();
        });
        srv.start();
        String base = "http://127.0.0.1:" + srv.getAddress().getPort(), apk = base + "/files/v2.10.0/TVRemote.apk";
        Updates u = new Updates(url -> (HttpURLConnection) url.openConnection(), base + "/latest", base + "/files/");
        File dir = Files.createTempDirectory("updates").toFile(), to = new File(dir, "update.apk"), part = new File(dir, "update.apk.part");

        check("2.10 is newer than 2.9", Updates.newer("2.10.0", "2.9.4"));
        check("the same version isn't newer", !Updates.newer("2.3", "2.3.0") && !Updates.newer("2.3.0", "2.3"));
        check("older isn't newer", !Updates.newer("2.2.9", "2.3.0"));
        check("nonsense is never newer", !Updates.newer("latest", "2.3.0") && !Updates.newer("99999999999", "2.3.0") && !Updates.newer("", "2.3.0") && !Updates.newer(null, "2.3.0"));

        answer = release("v2.10.0", "TVRemote.apk", apk, file.length, sha.toString(), "");
        Updates.Release r = u.check("2.9.0");
        check("finds the APK of a newer release", r != null && r.version.equals("2.10.0") && r.url.equals(apk) && r.notes.equals("What's new"));
        check("nothing to do on the latest version", u.check("2.10.0") == null);
        int[] last = {-1};
        u.download(r, to, p -> last[0] = p);
        check("downloads it whole", last[0] == 100 && java.util.Arrays.equals(Files.readAllBytes(to.toPath()), file) && !part.exists());

        Files.delete(to.toPath());
        hiccups = 2;
        u.download(r, to, p -> { });
        check("a connection that breaks twice doesn't stop it", hiccups == 0 && java.util.Arrays.equals(Files.readAllBytes(to.toPath()), file));

        answer = release("v2.10.0", "TVRemote.apk", apk, file.length, "00" + sha.substring(2), "");
        Updates.Release bad = u.check("2.9.0");
        Files.delete(to.toPath());
        check("a file that doesn't match its checksum is thrown away", refuses(() -> u.download(bad, to, p -> { })) && !to.exists() && !part.exists());
        answer = release("v2.10.0", "TVRemote.apk", apk, file.length + 5, null, "");
        Updates.Release cut = u.check("2.9.0");
        check("so is one that was cut short", refuses(() -> u.download(cut, to, p -> { })) && !to.exists() && !part.exists());
        answer = release("v2.10.0", "TVRemote.apk", apk, 1000, null, "");
        Updates.Release fat = u.check("2.9.0");
        check("and one longer than announced", refuses(() -> u.download(fat, to, p -> { })) && !to.exists() && !part.exists());

        answer = release("v2.10.0", "TVRemote.apk", "https://example.com/TVRemote.apk", file.length, null, "");
        check("a file from anywhere else is refused", refuses(() -> u.check("2.9.0")));
        answer = release("v2.10.0", "TVRemote.apk", apk, 1L << 40, null, "");
        check("an absurd size is refused", refuses(() -> u.check("2.9.0")));
        answer = release("v2.10.0", "source.zip", apk, file.length, null, "");
        check("a release without an APK is no update", u.check("2.9.0") == null);
        answer = release("v2.10.0", "TVRemote.apk", apk, file.length, null, ",\"prerelease\":true");
        check("a pre-release is no update", u.check("2.9.0") == null);
        answer = "<html>login</html>";
        check("a Wi-Fi login page is an error, not a crash", refuses(() -> u.check("2.9.0")));
        code = 403;
        check("so is a refusal", refuses(() -> u.check("2.9.0")));
        code = 404;
        check("no releases yet: nothing to do", u.check("2.9.0") == null);
        srv.stop(0);
        System.out.println(failed ? "\nFAILED" : "\nALL PASSED");
        System.exit(failed ? 1 : 0);
    }
}
