import app.tvremote.core.*;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/**
 * JVM-only test harness: serves the ui folder and routes /api/* to the app's core.
 * /life?event=background|foreground|network[&ip=127.0.0.2&band=5] stands in for what Android tells the app.
 */
public class Harness {
    public static void main(String[] args) throws Exception {
        Path cfg = Paths.get(args[0]), ui = Paths.get(args[1]).toAbsolutePath().normalize();
        int port = Integer.parseInt(args[2]);
        Tv.Store store = new Tv.Store() {
            public String load() { try { return new String(Files.readAllBytes(cfg), StandardCharsets.UTF_8); } catch (IOException e) { return null; } }
            public String defaults() { return System.getenv("TVREMOTE_DEFAULTS"); }
            public boolean save(String json) { try { Files.write(cfg, json.getBytes(StandardCharsets.UTF_8)); return true; } catch (IOException e) { return false; } }
        };
        final String[] wifi = {System.getenv("TVREMOTE_WIFI_IP"), System.getenv("TVREMOTE_WIFI_BAND")};
        Tv tv = new Tv(store, new Tv.Hooks() {
            public void beforeDiscover() {}
            public void afterDiscover() {}
            public boolean onWifi() { return true; }
            public String band() { return wifi[1]; }
            public java.net.Socket socket() throws IOException {          // a Wi-Fi is played by one of the loopback addresses
                java.net.Socket s = new java.net.Socket();
                if (wifi[0] != null) s.bind(new InetSocketAddress(wifi[0], 0));
                return s;
            }
        }, new Journal(args.length > 3 ? new File(args[3]) : null));
        Api api = new Api(tv);
        Presses presses = new Presses(api);
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        srv.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        srv.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath(), q = ex.getRequestURI().getRawQuery();
            byte[] out; String type;
            if (p.startsWith("/api/")) {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                java.util.concurrent.CompletableFuture<String> res = new java.util.concurrent.CompletableFuture<>();
                if (Presses.covers(p)) presses.add(ex.getRequestMethod(), p, body, res::complete);       // as the app does
                else res.complete(api.handle(ex.getRequestMethod(), p + (q != null ? "?" + q : ""), body));
                out = res.join().getBytes(StandardCharsets.UTF_8);
                type = "application/json";
            } else if (p.equals("/life")) {
                if (q.contains("background")) tv.background();
                else if (q.contains("foreground")) tv.foreground();
                else {
                    if (q.contains("ip=")) { wifi[0] = q.replaceAll(".*ip=([0-9.]+).*", "$1"); wifi[1] = q.contains("band=") ? q.replaceAll(".*band=(\\d).*", "$1") : null; }
                    tv.networkChanged("test");
                }
                out = "{}".getBytes(StandardCharsets.UTF_8); type = "application/json";
            } else {
                Path f = ui.resolve(p.equals("/") ? "index.html" : p.substring(1)).normalize();
                if (!f.startsWith(ui) || !Files.isRegularFile(f)) { ex.sendResponseHeaders(404, -1); return; }
                out = Files.readAllBytes(f);
                type = p.endsWith(".css") ? "text/css" : p.endsWith(".js") ? "text/javascript" : p.endsWith(".webp") ? "image/webp" : "text/html; charset=utf-8";
            }
            ex.getResponseHeaders().add("Content-Type", type);
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(out); }
        });
        srv.start();
        System.out.println("java core harness on http://127.0.0.1:" + port);
    }
}
