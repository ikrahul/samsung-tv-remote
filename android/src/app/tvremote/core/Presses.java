package app.tvremote.core;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Button presses and typed text, one at a time in the order they were made.
 *
 * When a press fails, the ones already waiting behind it fail with it. Otherwise ten impatient taps at a TV that is
 * off would each wait their turn, and the last ones could reach the TV long after the person gave up.
 */
public final class Presses {
    public interface Reply { void done(String json); }

    private final Api api;
    private final ExecutorService one = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tv-presses");
        t.setDaemon(true);
        return t;
    });
    private long issued;                                   // tickets handed out so far; guarded by this
    private long failedUpTo;                               // tickets up to this one share the last failure
    private String failure;

    public Presses(Api api) { this.api = api; }

    /** Does this call belong in the queue? The rest (status, power, pairing...) must not wait behind presses. */
    public static boolean covers(String path) {
        return path != null && (path.equals("/api/key") || path.equals("/api/text") || path.startsWith("/api/type"));
    }

    public void add(final String method, final String path, final String body, final Reply reply) {
        final boolean press = !path.startsWith("/api/type");   // the typist's calls are only kept in order
        final long ticket;
        synchronized (this) { ticket = ++issued; }
        one.execute(() -> {
            String out = null;
            if (press) synchronized (this) { if (ticket <= failedUpTo) out = failure; }
            if (out == null) {
                out = api.handle(method, path, body);
                if (press && !J.parse(out).optBoolean("ok")) synchronized (this) { failedUpTo = issued; failure = out; }
            }
            reply.done(out);
        });
    }
}
