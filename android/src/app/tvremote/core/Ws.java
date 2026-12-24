package app.tvremote.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal RFC 6455 websocket client: the Samsung TV's remote API is a websocket.
 *
 * After start(), one reader thread owns all reading. alive() proves the link works by a ping round trip
 * (the TV answers in about 10 ms); a socket that merely looks open proves nothing after the phone has slept.
 */
final class Ws {
    interface Listener {
        void onText(String text);
        /** Called exactly once, when the connection has ended for whatever reason. */
        void onClosed(String why);
    }

    /** Chooses the request path once it's known which of the phone's addresses the TV will see. */
    interface Path { String from(String localAddress); }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SecureRandom RNG = new SecureRandom();

    private final Socket sock;      // what we read/write (TLS)
    private final Socket raw;       // the plain TCP socket under it: closing this always unblocks a reader
    private final InputStream in;
    private final OutputStream out;
    private byte[] buf = new byte[0];
    private final ReentrantLock sendLock = new ReentrantLock();
    private final Object pongLock = new Object();
    private long pingSeq, pongSeq;                       // guarded by pongLock
    private volatile long rxNano = System.nanoTime(), rxWall = System.currentTimeMillis();
    private volatile boolean closed;

    private Ws(Socket sock, Socket raw) throws IOException {
        this.sock = sock;
        this.raw = raw;
        this.in = sock.getInputStream();
        this.out = sock.getOutputStream();
    }

    static Ws connect(Socket raw, String host, int port, Path path, boolean secure, int timeoutMs) throws IOException {
        try {
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
        } catch (IOException | RuntimeException e) {     // Android can throw SecurityException & co. here
            try { raw.close(); } catch (IOException ignore) {}
            throw e instanceof IOException ? (IOException) e : new IOException(String.valueOf(e.getMessage()), e);
        }
        raw.setSoTimeout(timeoutMs);
        raw.setTcpNoDelay(true);
        raw.setKeepAlive(true);
        Socket s = raw;
        if (secure) {
            // The TV uses a self-signed certificate, so it can't be checked against a CA. We only
            // ever connect to the LAN address that was configured for the TV.
            try {
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{new X509TrustManager() {
                    public void checkClientTrusted(X509Certificate[] c, String a) {}
                    public void checkServerTrusted(X509Certificate[] c, String a) {}
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }}, RNG);
                SSLSocket ssl = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
                ssl.startHandshake();
                s = ssl;
            } catch (IOException e) {
                try { raw.close(); } catch (IOException ignore) {}
                throw e;
            } catch (Exception e) {
                try { raw.close(); } catch (IOException ignore) {}
                throw new IOException("TLS setup failed: " + e);
            }
        }
        Ws ws = new Ws(s, raw);
        try {
            ws.handshake(host, port, path.from(raw.getLocalAddress().getHostAddress()));
        } catch (IOException | RuntimeException e) {
            ws.close();
            throw e;
        }
        return ws;
    }

    private void handshake(String host, int port, String path) throws IOException {
        byte[] keyBytes = new byte[16];
        RNG.nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        int end;
        while ((end = indexOfHeaderEnd(buf)) < 0) {
            fill();
            if (buf.length > 65536) throw new IOException("oversized handshake response");
        }
        String head = new String(buf, 0, end, StandardCharsets.ISO_8859_1);
        buf = Arrays.copyOfRange(buf, end + 4, buf.length);
        String[] lines = head.split("\r\n");
        String[] status = lines[0].split(" ");
        if (status.length < 2 || !status[1].equals("101")) throw new IOException("websocket upgrade refused: " + lines[0]);
        String accept = null;
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0 && lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT).equals("sec-websocket-accept"))
                accept = lines[i].substring(c + 1).trim();
        }
        String want;
        try {
            want = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.ISO_8859_1)));
        } catch (Exception e) {
            throw new IOException(e);
        }
        if (!want.equals(accept)) throw new IOException("bad Sec-WebSocket-Accept from TV");
    }

    private static int indexOfHeaderEnd(byte[] b) {
        for (int i = 0; i + 3 < b.length; i++)
            if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') return i;
        return -1;
    }

    /** Reads more bytes into the buffer. */
    private void fill() throws IOException {
        byte[] tmp = new byte[8192];
        int n = in.read(tmp);
        if (n < 0) throw new IOException("TV closed the connection");
        byte[] nb = Arrays.copyOf(buf, buf.length + n);
        System.arraycopy(tmp, 0, nb, buf.length, n);
        buf = nb;
        rxNano = System.nanoTime();
        rxWall = System.currentTimeMillis();
    }

    private void need(int n) throws IOException {
        while (buf.length < n) fill();
    }

    /** Starts the reader thread. From here on nothing else may read from this socket. */
    void start(final Listener l) throws IOException {
        sock.setSoTimeout(0);                            // the reader blocks; closing the raw socket unblocks it
        Thread t = new Thread(() -> {
            String why = "closed";
            try {
                while (!closed) l.onText(recv());
            } catch (IOException | RuntimeException e) {
                why = String.valueOf(e.getMessage());
            } finally {
                close();
                l.onClosed(why);
            }
        }, "tv-reader");
        t.setDaemon(true);
        t.start();
    }

    boolean isOpen() { return !closed; }

    /** Milliseconds since the TV last sent anything. Uses both clocks: one of them stops while a phone sleeps. */
    long quietFor() {
        return Math.max((System.nanoTime() - rxNano) / 1_000_000, System.currentTimeMillis() - rxWall);
    }

    /** Round trip to the TV. Only the answer to THIS ping counts, not old data still waiting in the socket. */
    boolean alive(long withinMs) {
        if (closed) return false;
        long mine, end = System.nanoTime() + withinMs * 1_000_000;
        synchronized (pongLock) { mine = ++pingSeq; }
        byte[] payload = new byte[8];
        for (int i = 0; i < 8; i++) payload[i] = (byte) (mine >> (8 * (7 - i)));
        try { sendFrame(0x9, payload); } catch (IOException | RuntimeException e) { return false; }
        synchronized (pongLock) {
            while (pongSeq < mine && !closed) {
                long left = (end - System.nanoTime()) / 1_000_000;
                if (left <= 0) return false;
                try { pongLock.wait(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            return pongSeq >= mine;
        }
    }

    /** Next complete text message. */
    private String recv() throws IOException {
        java.io.ByteArrayOutputStream msg = new java.io.ByteArrayOutputStream();
        while (true) {
            need(2);
            int b0 = buf[0] & 0xFF, b1 = buf[1] & 0xFF;
            boolean fin = (b0 >> 7) != 0;
            int op = b0 & 0x0F;
            boolean masked = (b1 >> 7) != 0;
            long len = b1 & 0x7F;
            int off = 2;
            if (len == 126) {
                need(4);
                len = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                off = 4;
            } else if (len == 127) {
                need(10);
                len = 0;
                for (int i = 2; i < 10; i++) len = (len << 8) | (buf[i] & 0xFF);
                off = 10;
            }
            if (len > (1 << 24)) throw new IOException("frame too large");
            byte[] mask = null;
            if (masked) {
                need(off + 4);
                mask = Arrays.copyOfRange(buf, off, off + 4);
                off += 4;
            }
            need(off + (int) len);
            byte[] payload = Arrays.copyOfRange(buf, off, off + (int) len);
            if (masked) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
            buf = Arrays.copyOfRange(buf, off + (int) len, buf.length);
            if (op == 0x9) {
                sendFrame(0xA, payload);
            } else if (op == 0xA) {
                if (payload.length == 8) {
                    long seq = 0;
                    for (byte x : payload) seq = (seq << 8) | (x & 0xFF);
                    synchronized (pongLock) { pongSeq = Math.max(pongSeq, seq); pongLock.notifyAll(); }
                }
            } else if (op == 0x8) {
                String reason = payload.length > 2 ? " (" + new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8) + ")" : "";
                throw new IOException("TV closed the connection" + reason);
            } else if (op == 0x1 || op == 0x2 || op == 0x0) {
                msg.write(payload, 0, payload.length);
                if (fin) return new String(msg.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        int n = payload.length;
        byte[] header;
        if (n < 126) {
            header = new byte[]{(byte) (0x80 | opcode), (byte) (0x80 | n)};
        } else if (n < 65536) {
            header = new byte[]{(byte) (0x80 | opcode), (byte) (0x80 | 126), (byte) (n >> 8), (byte) n};
        } else {
            header = new byte[10];
            header[0] = (byte) (0x80 | opcode);
            header[1] = (byte) (0x80 | 127);
            for (int i = 0; i < 8; i++) header[2 + i] = (byte) (((long) n) >> (8 * (7 - i)));
        }
        byte[] mask = new byte[4];
        RNG.nextBytes(mask);
        byte[] frame = new byte[header.length + 4 + n];
        System.arraycopy(header, 0, frame, 0, header.length);
        System.arraycopy(mask, 0, frame, header.length, 4);
        for (int i = 0; i < n; i++) frame[header.length + 4 + i] = (byte) (payload[i] ^ mask[i % 4]);
        sendLock.lock();
        try {
            if (closed) throw new IOException("connection closed");
            out.write(frame);
            out.flush();
        } finally {
            sendLock.unlock();
        }
    }

    void send(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Says goodbye if possible, then closes. Never blocks for long, even if another thread is stuck writing. */
    void close() {
        if (closed) return;
        try {
            if (sendLock.tryLock(50, TimeUnit.MILLISECONDS)) {
                try { if (!closed) sendFrame(0x8, new byte[]{0x03, (byte) 0xE8}); }
                catch (IOException | RuntimeException ignore) { /* already gone */ }
                finally { sendLock.unlock(); }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closed = true;
        try { raw.close(); } catch (IOException ignore) {}     // unblocks the reader and any stuck writer
        try { sock.close(); } catch (IOException | RuntimeException ignore) {}
        synchronized (pongLock) { pongLock.notifyAll(); }
    }
}
