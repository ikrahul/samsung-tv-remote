package app.tvremote.core;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** HTTP, discovery and Wake-on-LAN helpers. No Android dependencies. */
final class Net {
    private Net() {}

    /** What the TV says about itself at http://ip:8001/api/v2/. */
    static final class Info {
        String ip, name, model, udn, mac;
        String power = "on";

        JSONObject toJson() {
            return J.obj("ip", ip, "name", name == null ? JSONObject.NULL : name, "model", model == null ? JSONObject.NULL : model,
                    "udn", udn == null ? JSONObject.NULL : udn, "mac", mac == null ? JSONObject.NULL : mac, "power", power);
        }
    }

    static final class Resp {
        final int code;
        final String body;
        Resp(int code, String body) { this.code = code; this.body = body; }
    }

    /** One HTTP request. POST sends an empty body (Content-Length: 0), as the TV's launch API expects. */
    static Resp http(String url, String method, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod(method);
            c.setUseCaches(false);
            if (method.equals("POST")) {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(0);
                c.getOutputStream().close();
            }
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (is != null) {
                byte[] b = new byte[4096];
                int n;
                while ((n = is.read(b)) > 0 && bo.size() < 262_144) bo.write(b, 0, n);
                is.close();
            }
            return new Resp(code, new String(bo.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
    }

    /** Asks the TV's media-renderer service (UPnP, port 9197) for "Volume" or "Mute". Only reads. */
    static String rendering(String ip, String what, int timeoutMs) throws IOException {
        String service = "urn:schemas-upnp-org:service:RenderingControl:1";
        byte[] body = ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:Get" + what + " xmlns:u=\"" + service + "\">"
                + "<InstanceID>0</InstanceID><Channel>Master</Channel></u:Get" + what + "></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + ip + ":9197/upnp/control/RenderingControl1").openConnection();
        try {
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST");
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            c.setRequestProperty("SOAPACTION", "\"" + service + "#Get" + what + "\"");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (java.io.OutputStream o = c.getOutputStream()) { o.write(body); }
            if (c.getResponseCode() != 200) throw new IOException("code " + c.getResponseCode());
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream is = c.getInputStream()) {
                byte[] b = new byte[2048];
                int n;
                while ((n = is.read(b)) > 0 && bo.size() < 16_384) bo.write(b, 0, n);
            }
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("<Current" + what + ">\\s*(\\w+)\\s*<").matcher(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            if (!m.find()) throw new IOException("no value in the answer");
            return m.group(1);
        } finally {
            c.disconnect();
        }
    }

    static Info describe(String ip, int timeoutMs) {
        try {
            Resp r = http("http://" + ip + ":8001/api/v2/", "GET", timeoutMs);
            if (r.code != 200) return null;
            JSONObject d = J.parse(r.body);
            if (d == null) return null;
            JSONObject dev = d.optJSONObject("device");
            if (dev == null || J.str(dev, "modelName") == null) return null;      // something else that uses port 8001
            Info i = new Info();
            i.ip = ip;
            i.name = J.str(d, "name") != null ? J.str(d, "name") : J.str(dev, "name");
            i.model = J.str(dev, "modelName");
            i.udn = J.str(dev, "udn") != null ? J.str(dev, "udn") : J.str(d, "id");
            i.mac = J.str(dev, "wifiMac");
            String p = J.str(dev, "PowerState");
            i.power = p == null ? "on" : p.toLowerCase(Locale.ROOT);
            return i;
        } catch (IOException | RuntimeException e) {     // Android can throw SecurityException & co.
            return null;
        }
    }

    /** IPs of Samsung devices answering an SSDP search. Needs a multicast lock on Android (see Tv.Hooks). */
    static List<String> ssdpFindSamsung(int waitMs) {
        byte[] msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n"
                + "ST: urn:dial-multiscreen-org:service:dial:1\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        List<String> found = new ArrayList<>();
        MulticastSocket s = null;
        try {
            s = new MulticastSocket();
            s.setTimeToLive(2);
            s.setSoTimeout(500);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            for (int i = 0; i < 2; i++) s.send(new DatagramPacket(msg, msg.length, group, 1900));
            long end = System.currentTimeMillis() + waitMs;
            byte[] buf = new byte[8192];
            while (System.currentTimeMillis() < end) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String text = new String(p.getData(), 0, p.getLength(), StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
                String ip = p.getAddress().getHostAddress();
                if (text.contains("samsung") && !found.contains(ip)) found.add(ip);
            }
        } catch (IOException | RuntimeException ignore) {
            // multicast unavailable: the caller falls back to scanning the subnet
        } finally {
            if (s != null) s.close();
        }
        return found;
    }

    /** Local IPv4 /24 prefixes ("192.168.1.") of this device's Wi-Fi/LAN interfaces. */
    static List<String> localPrefixes() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) return out;
            for (NetworkInterface ni : Collections.list(nis)) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        String h = a.getHostAddress();
                        String prefix = h.substring(0, h.lastIndexOf('.') + 1);
                        if (!out.contains(prefix)) out.add(prefix);
                    }
                }
            }
        } catch (IOException | RuntimeException ignore) {
            // none
        }
        return out;
    }

    /** Fallback discovery: probe every address in the local /24s for a Samsung remote API. */
    static List<String> scanSubnets() {
        List<String> found = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(48);
        try {
            List<Future<String>> jobs = new ArrayList<>();
            for (String prefix : localPrefixes()) {
                for (int host = 1; host < 255; host++) {
                    final String ip = prefix + host;
                    jobs.add(pool.submit(() -> {
                        try (Socket s = new Socket()) {
                            s.connect(new InetSocketAddress(ip, 8001), 400);
                            return ip;
                        } catch (IOException e) {
                            return null;
                        }
                    }));
                }
            }
            long end = System.nanoTime() + 12_000_000_000L;
            for (Future<String> f : jobs) {
                try {
                    String ip = f.get(Math.max(1, (end - System.nanoTime()) / 1_000_000), TimeUnit.MILLISECONDS);
                    if (ip != null) found.add(ip);
                } catch (Exception ignore) {
                    // timed out or interrupted: skip this host
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return found;
    }

    /** Samsung TVs on the network (SSDP first, subnet scan if that finds nothing). */
    static List<Info> discover(int ssdpWaitMs) {
        List<String> ips = ssdpFindSamsung(ssdpWaitMs);
        if (ips.isEmpty()) ips = scanSubnets();
        List<Info> tvs = new ArrayList<>();
        for (String ip : ips) {
            Info i = describe(ip, 2000);
            if (i != null) tvs.add(i);
        }
        return tvs;
    }

    static void wakeOnLan(String mac, String ip) throws IOException {
        String hex = mac.replaceAll("[^0-9a-fA-F]", "");
        if (hex.length() != 12) throw new IOException("bad MAC address: " + mac);
        byte[] m = new byte[6];
        for (int i = 0; i < 6; i++) m[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        byte[] pkt = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) pkt[i] = (byte) 0xFF;
        for (int i = 0; i < 16; i++) System.arraycopy(m, 0, pkt, 6 + i * 6, 6);
        List<String> targets = new ArrayList<>();
        targets.add("255.255.255.255");
        if (ip != null && ip.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) targets.add(ip.substring(0, ip.lastIndexOf('.') + 1) + "255");
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            for (String t : targets)
                for (int port : new int[]{9, 7}) s.send(new DatagramPacket(pkt, pkt.length, InetAddress.getByName(t), port));
        }
    }
}
