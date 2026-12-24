package app.tvremote.core;

import org.json.JSONObject;

/**
 * The remote's "server": maps the page's /api/... calls onto a {@link Tv}. The same routes the
 * Python server offers, so one page works against both. Used in-process by the Android app.
 */
public final class Api {
    private final Tv tv;
    private static final int MAX_BODY = 16_384;

    public Api(Tv tv) { this.tv = tv; }

    public Tv tv() { return tv; }

    /** Handles one call and always returns a JSON object string with an "ok" field. */
    public String handle(String method, String pathAndQuery, String body) {
        String path = pathAndQuery == null ? "" : pathAndQuery;
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }
        JSONObject b = body != null && body.length() <= MAX_BODY ? J.parse(body) : null;
        if (b == null) b = new JSONObject();
        try {
            JSONObject extra = route(method, path, query, b);
            JSONObject res = extra != null ? extra : new JSONObject();
            J.put(res, "ok", true);
            return res.toString();
        } catch (TvException e) {
            return J.obj("ok", false, "error", String.valueOf(e.getMessage()), "needs_pairing", e.needsPairing).toString();
        } catch (RuntimeException e) {
            tv.journal.log(path + ": " + e);                  // for the diary; the person gets plain words
            return J.obj("ok", false, "error", "Something went wrong. Try again.", "needs_pairing", false).toString();
        }
    }

    private JSONObject route(String method, String path, String query, JSONObject b) throws TvException {
        if (method.equals("GET")) {
            switch (path) {
                case "/api/status": return J.obj("status", tv.status(query.contains("app=1")));
                case "/api/volume": return tv.volume();
                case "/api/log": return J.obj("log", tv.journal.dump());
                case "/api/apps": return J.obj("apps", tv.apps(query.contains("refresh=1")));
                default: throw new TvException("not found");
            }
        }
        switch (path) {
            case "/api/key": tv.key(b.optString("key", "")); return null;
            case "/api/text": tv.text(b.optString("text", "")); return null;
            case "/api/power": return tv.power();
            case "/api/app": tv.launch(b.optString("id", "")); return null;
            case "/api/pair": return tv.pair();
            case "/api/discover": return J.obj("tvs", tv.discover());
            case "/api/config": return tv.setIp(b.optString("ip", ""));
            case "/api/type/arm": return J.obj("typing", tv.typer.arm(b.optString("app", "YouTube")));
            case "/api/type/stop": tv.typer.disarm(null); return J.obj("typing", tv.typer.status());
            case "/api/type/submit": return tv.typer.requestSubmit();
            case "/api/type": return tv.typer.setText(b.optString("text", ""));
            default: throw new TvException("not found");
        }
    }
}
