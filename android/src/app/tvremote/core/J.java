package app.tvremote.core;

import org.json.JSONException;
import org.json.JSONObject;

/** Tiny wrappers so the rest of the code doesn't deal with org.json's checked exceptions. */
final class J {
    private J() {}

    static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    static void put(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** Parses an object, or returns null if the text isn't one. */
    static JSONObject parse(String s) {
        if (s == null) return null;
        try { return new JSONObject(s); } catch (JSONException e) { return null; }
    }

    /** Value as a string, or null if missing/JSON null. */
    static String str(JSONObject o, String k) {
        if (o == null || !o.has(k) || o.isNull(k)) return null;
        return o.optString(k);
    }
}
