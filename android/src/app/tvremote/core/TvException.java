package app.tvremote.core;

/** A failure the UI should show to the person. needsPairing makes the UI offer the Pair button. */
public class TvException extends Exception {
    public final boolean needsPairing;

    public TvException(String message) { this(message, false); }

    public TvException(String message, boolean needsPairing) {
        super(message);
        this.needsPairing = needsPairing;
    }

    public TvException(String message, Throwable cause) {
        super(message, cause);
        this.needsPairing = false;
    }
}
