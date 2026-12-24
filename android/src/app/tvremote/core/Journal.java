package app.tvremote.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * A short diary of what the connection did, so a "sometimes it doesn't work" can be explained afterwards.
 * Survives restarts. Never contains pairing tokens, typed text or which buttons were pressed.
 */
public final class Journal {
    private static final int KEEP = 400;
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final File file;
    private final SimpleDateFormat stamp = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT);
    private int sinceRewrite;

    /** file may be null (memory only). */
    public Journal(File file) {
        this.file = file;
        if (file == null || !file.exists()) return;
        try {
            String[] old = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).split("\n");
            for (int i = Math.max(0, old.length - KEEP / 2); i < old.length; i++) if (!old[i].isEmpty()) lines.add(old[i]);
        } catch (IOException | RuntimeException ignore) {
            // an unreadable old diary is not worth failing for
        }
        rewrite();
    }

    public synchronized void log(String what) {
        String line = stamp.format(new Date()) + "  " + what;
        lines.add(line);
        while (lines.size() > KEEP) lines.poll();
        if (file == null) return;
        if (++sinceRewrite > KEEP) { rewrite(); return; }
        write(line + "\n", true);
    }

    public synchronized String dump() { return String.join("\n", lines); }

    private synchronized void rewrite() {
        sinceRewrite = 0;
        write(lines.isEmpty() ? "" : String.join("\n", lines) + "\n", false);
    }

    private void write(String text, boolean append) {
        try (FileOutputStream o = new FileOutputStream(file, append)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignore) {
            // a full disk must never break the remote
        }
    }
}
