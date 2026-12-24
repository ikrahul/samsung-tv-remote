package app.tvremote.core;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Types into apps that draw their own keyboard (YouTube) by steering it with the D-pad.
 *
 * YouTube's search keyboard ignores the TV's text-input command, so we do what a person does:
 * move the highlight to each key and press OK. The layout and moves were checked key-by-key
 * against the real TV (letters page) or read from a photo of it (symbols page):
 *
 *   letters page ("abc")              symbols page ("sym"), reached with &123, left with ABC
 *     A B C D E F G  [Del]              1 2 3 & # ( )  [Del]
 *     H I J K L M N  [&123]             4 5 6 @ ! ? :  [ABC]
 *     O P Q R S T U  [Lang]             7 8 9 . - _ "
 *     V W X Y Z - '                     0 / $ % + [ ]
 *     [SPACE] [CLEAR] [SEARCH]          [SPACE] [CLEAR] [SEARCH]
 *
 * One key at a time. Right from column 7 reaches the key beside the row; Down from the second key
 * of the bottom letter row lands on SPACE, and Up from SPACE returns there; SPACE/CLEAR/SEARCH are
 * neighbours. Switching pages leaves the highlight on the same spot (&123 <-> ABC).
 *
 * It tracks where the highlight is, so it only works if nothing else moves it: typing requires
 * arm() (search open, A highlighted) and the typist disarms if a D-pad key is pressed by hand.
 */
public final class Typer {
    public static final String YT_APP_ID = "111299001912";
    static final int MAX_TYPED = 120;

    /** What the typist needs from the TV. */
    public interface Keys {
        void press(String key) throws TvException;
        /** Throws if the TV didn't answer, which is not the same as "no". */
        boolean appVisible(String appId) throws TvException;
    }

    private static final String[] PAGE_NAMES = {"abc", "sym"};
    private static final Map<String, String[]> ROWS = new HashMap<>();
    private static final Map<String, String[]> SIDE = new HashMap<>();
    private static final Set<String> NAV_KEYS = new HashSet<>(Arrays.asList(
            "KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT", "KEY_ENTER", "KEY_RETURN", "KEY_HOME",
            "KEY_EXIT", "KEY_MENU", "KEY_SOURCE", "KEY_POWER"));
    static final String HOME = "abc/g/0/0";   // a fresh search keyboard opens on the letters page with A highlighted

    private static final Map<String, List<String[]>> GRAPH = new HashMap<>();   // node -> [key, nextNode]
    private static final Map<Character, List<String>> CHAR_NODES = new HashMap<>();
    private static final List<String> DELETE = new ArrayList<>(), CLEAR = new ArrayList<>(), SEARCH = new ArrayList<>();

    static {
        ROWS.put("abc", new String[]{"abcdefg", "hijklmn", "opqrstu", "vwxyz-'"});
        ROWS.put("sym", new String[]{"123&#()", "456@!?:", "789.-_\"", "0/$%+[]"});
        SIDE.put("abc", new String[]{"Delete", "&123", "Language"});
        SIDE.put("sym", new String[]{"Delete", "ABC"});
        for (String page : PAGE_NAMES) {
            String[] rows = ROWS.get(page);
            for (int r = 0; r < rows.length; r++) {
                for (int c = 0; c < rows[r].length(); c++) {
                    String n = node(page, "g", r, c);
                    if (c + 1 < rows[r].length()) {
                        link(n, "KEY_RIGHT", node(page, "g", r, c + 1));
                        link(node(page, "g", r, c + 1), "KEY_LEFT", n);
                    }
                    if (r + 1 < rows.length) {
                        link(n, "KEY_DOWN", node(page, "g", r + 1, c));
                        link(node(page, "g", r + 1, c), "KEY_UP", n);
                    }
                    char ch = rows[r].charAt(c);
                    List<String> l = CHAR_NODES.get(ch);
                    if (l == null) CHAR_NODES.put(ch, l = new ArrayList<>());
                    l.add(n);
                }
            }
            for (int i = 0; i < SIDE.get(page).length; i++) {      // keys beside the grid, level with its first rows
                link(node(page, "g", i, 6), "KEY_RIGHT", node(page, "r", i));
                link(node(page, "r", i), "KEY_LEFT", node(page, "g", i, 6));
            }
            link(node(page, "g", 3, 1), "KEY_DOWN", page + "/b/space");
            link(page + "/b/space", "KEY_UP", node(page, "g", 3, 1));
            link(page + "/b/space", "KEY_RIGHT", page + "/b/clear");
            link(page + "/b/clear", "KEY_LEFT", page + "/b/space");
            link(page + "/b/clear", "KEY_RIGHT", page + "/b/search");
            link(page + "/b/search", "KEY_LEFT", page + "/b/clear");
            DELETE.add(node(page, "r", 0));
            CLEAR.add(page + "/b/clear");
            SEARCH.add(page + "/b/search");
        }
        // &123 and ABC are the same physical key (second key beside the grid); OK flips the page.
        link("abc/r/1", "KEY_ENTER", "sym/r/1");
        link("sym/r/1", "KEY_ENTER", "abc/r/1");
        List<String> spaces = new ArrayList<>();
        for (String page : PAGE_NAMES) spaces.add(page + "/b/space");
        CHAR_NODES.put(' ', spaces);
    }

    private static String node(String page, String kind, int a, int b) { return page + "/" + kind + "/" + a + "/" + b; }
    private static String node(String page, String kind, int a) { return page + "/" + kind + "/" + a; }

    private static void link(String a, String key, String b) {
        List<String[]> l = GRAPH.get(a);
        if (l == null) GRAPH.put(a, l = new ArrayList<>());
        l.add(new String[]{key, b});
    }

    /** Shortest list of {key, node} steps from src to the nearest of dsts. */
    static List<String[]> bfs(Map<String, List<String[]>> graph, String src, Collection<String> dsts) throws TvException {
        Set<String> goal = new HashSet<>(dsts);
        if (goal.contains(src)) return new ArrayList<>();
        Map<String, String[]> seen = new HashMap<>();     // node -> {prevNode, key}
        seen.put(src, null);
        ArrayDeque<String> q = new ArrayDeque<>();
        q.add(src);
        while (!q.isEmpty()) {
            String cur = q.poll();
            List<String[]> edges = graph.get(cur);
            if (edges == null) continue;
            for (String[] e : edges) {
                String nxt = e[1];
                if (seen.containsKey(nxt)) continue;
                seen.put(nxt, new String[]{cur, e[0]});
                if (goal.contains(nxt)) {
                    List<String[]> steps = new ArrayList<>();
                    String n = nxt;
                    while (seen.get(n) != null) {
                        String[] prev = seen.get(n);
                        steps.add(0, new String[]{prev[1], n});
                        n = prev[0];
                    }
                    return steps;
                }
                q.add(nxt);
            }
        }
        throw new TvException("No known route on the on-screen keyboard.");
    }

    static String label(String n) {
        if (n == null) return null;
        String[] p = n.split("/");
        if (p[1].equals("g")) return String.valueOf(ROWS.get(p[0])[Integer.parseInt(p[2])].charAt(Integer.parseInt(p[3]))).toUpperCase(Locale.ROOT);
        if (p[1].equals("r")) return SIDE.get(p[0])[Integer.parseInt(p[2])];
        return Character.toUpperCase(p[2].charAt(0)) + p[2].substring(1);
    }

    /** One app's own search keyboard: which presses move the highlight, and where each character is. */
    static final class Layout {
        final String app, appId, home;
        final Map<String, List<String[]>> graph;
        final Map<String, String> labels = new HashMap<>();
        final Map<Character, List<String>> chars;
        final List<String> delete, clear, search;
        int pace = 1;                       // multiplies the pause between key presses

        Layout(String app, String appId, String home, Map<String, List<String[]>> graph, Map<Character, List<String>> chars,
               List<String> delete, List<String> clear, List<String> search) {
            this.app = app; this.appId = appId; this.home = home; this.graph = graph; this.chars = chars;
            this.delete = delete; this.clear = clear; this.search = search;
        }

        String homeLabel() { return labels.get(home); }
    }

    private static final Map<String, Layout> LAYOUTS = new HashMap<>();

    static {
        Layout yt = new Layout("YouTube", YT_APP_ID, HOME, GRAPH, CHAR_NODES, DELETE, CLEAR, SEARCH);
        for (Map.Entry<String, List<String[]>> e : GRAPH.entrySet()) {
            yt.labels.put(e.getKey(), label(e.getKey()));
            for (String[] edge : e.getValue()) yt.labels.put(edge[1], label(edge[1]));
        }
        LAYOUTS.put(yt.app, yt);

        // Prime Video: a 6x6 grid. Checked on the TV: Down from 5 is Space, and Up from Space returns to 5.
        LAYOUTS.put("Prime Video", rowsLayout("Prime Video", "3201910019365", new String[]{"abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890"},
                new double[]{2, 2, 2}, false));
        // Couch TV: QWERTY with staggered rows. Movement rules transcribed from its own code (v0.4.0).
        LAYOUTS.put("Couch TV", rowsLayout("Couch TV", "CouchTV001.CouchTV", new String[]{"qwertyuiop", "asdfghjkl", "zxcvbnm", "1234567890"},
                new double[]{4, 3, 3}, true));
        LAYOUTS.put("Hotstar", hotstarLayout());
        LAYOUTS.put("Netflix", netflixLayout());
    }

    /**
     * Netflix: SPACE and DELETE are a wide pair above a straight 6x6 grid. Checked on the TV: Down from SPACE
     * always lands on b (the key under its middle), wherever the highlight came from.
     */
    private static Layout netflixLayout() {
        String[] rows = {"abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890"};
        Map<String, List<String[]>> g = new HashMap<>();
        Map<Character, List<String>> chars = new HashMap<>();
        Map<String, String> labels = new HashMap<>();
        String space = "b/space", delete = "b/delete";
        for (int r = 0; r < rows.length; r++) {
            for (int c = 0; c < rows[r].length(); c++) {
                String n = "g/" + r + "/" + c;
                labels.put(n, String.valueOf(rows[r].charAt(c)));
                chars.put(rows[r].charAt(c), new ArrayList<>(Arrays.asList(n)));
                if (c + 1 < rows[r].length()) {
                    link(g, n, "KEY_RIGHT", "g/" + r + "/" + (c + 1));
                    link(g, "g/" + r + "/" + (c + 1), "KEY_LEFT", n);
                }
                if (r + 1 < rows.length) {
                    link(g, n, "KEY_DOWN", "g/" + (r + 1) + "/" + c);
                    link(g, "g/" + (r + 1) + "/" + c, "KEY_UP", n);
                }
            }
        }
        for (int c = 0; c < 3; c++) {                           // a b c sit under SPACE, d e f under DELETE
            link(g, "g/0/" + c, "KEY_UP", space);
            link(g, "g/0/" + (c + 3), "KEY_UP", delete);
        }
        link(g, space, "KEY_DOWN", "g/0/1");
        link(g, space, "KEY_RIGHT", delete);
        link(g, delete, "KEY_LEFT", space);
        labels.put(space, "Space");
        labels.put(delete, "Delete");
        chars.put(' ', new ArrayList<>(Arrays.asList(space)));
        Layout l = new Layout("Netflix", "3201907018807", "g/0/0", g, chars, Arrays.asList(delete), new ArrayList<>(), new ArrayList<>());
        l.labels.putAll(labels);
        return l;
    }

    static final String HOTSTAR_ID = "hotstar-unlisted";   // its real app id is unknown, so the TV can't be asked about it

    /**
     * Hotstar (from photos, corrected on the TV): a letters page and a 123 page. "." is an empty spot, "<" is
     * delete. Only moves between keys directly beside/above each other are used, plus SPACE, which is entered
     * from and left to the left-most key of the bottom row (v, or 9): on the TV, Up from SPACE went to 9.
     * Hotstar also drops presses that arrive quickly, so it is typed at a third of the speed.
     */
    private static Layout hotstarLayout() {
        String[] names = {"abc", "num"};
        String[][] pages = {{"abcdefg", "hijklmn", "opqrstu", "vwxyz.<"}, {"1234", "5678", "90.<"}};
        int[][] entry = {{3, 0}, {2, 0}};
        Map<String, List<String[]>> g = new HashMap<>();
        Map<Character, List<String>> chars = new HashMap<>();
        Map<String, String> labels = new HashMap<>();
        List<String> delete = new ArrayList<>(), spaces = new ArrayList<>();
        for (int p = 0; p < 2; p++) {
            String page = names[p];
            String[] rows = pages[p];
            for (int r = 0; r < rows.length; r++) {
                for (int c = 0; c < rows[r].length(); c++) {
                    char ch = rows[r].charAt(c);
                    if (ch == '.') continue;
                    String n = node(page, "g", r, c);
                    labels.put(n, ch == '<' ? "Delete" : String.valueOf(ch).toUpperCase(Locale.ROOT));
                    if (ch == '<') delete.add(n);
                    else chars.put(ch, new ArrayList<>(Arrays.asList(n)));
                    if (c + 1 < rows[r].length() && rows[r].charAt(c + 1) != '.') {
                        link(g, n, "KEY_RIGHT", node(page, "g", r, c + 1));
                        link(g, node(page, "g", r, c + 1), "KEY_LEFT", n);
                    }
                    if (r + 1 < rows.length && c < rows[r + 1].length() && rows[r + 1].charAt(c) != '.') {
                        link(g, n, "KEY_DOWN", node(page, "g", r + 1, c));
                        link(g, node(page, "g", r + 1, c), "KEY_UP", n);
                    }
                }
            }
            String space = page + "/b/space", flip = page + "/b/flip", near = node(page, "g", entry[p][0], entry[p][1]);
            labels.put(space, "Space");
            labels.put(flip, p == 0 ? "123" : "ABC");
            spaces.add(space);
            link(g, near, "KEY_DOWN", space);
            link(g, space, "KEY_UP", near);
            link(g, space, "KEY_RIGHT", flip);
            link(g, flip, "KEY_LEFT", space);
        }
        link(g, "abc/b/flip", "KEY_ENTER", "num/b/flip");      // 123 <-> ABC: highlight stays on that button
        link(g, "num/b/flip", "KEY_ENTER", "abc/b/flip");
        chars.put(' ', spaces);
        Layout l = new Layout("Hotstar", HOTSTAR_ID, "abc/g/0/0", g, chars, delete, new ArrayList<>(), new ArrayList<>());
        l.labels.putAll(labels);
        l.pace = 3;
        return l;
    }

    private static void link(Map<String, List<String[]>> g, String a, String key, String b) {
        List<String[]> l = g.get(a);
        if (l == null) g.put(a, l = new ArrayList<>());
        l.add(new String[]{key, b});
    }

    /**
     * Keyboards made of rows of keys, followed by a SPACE / DELETE / CLEAR row. With nearestCentre, rows are
     * centred in 10 key units and Up/Down go to the key whose centre is nearest (a tie goes to the left one);
     * otherwise it is a straight grid and only the bottom-row moves checked on the TV are used.
     */
    private static Layout rowsLayout(String app, String appId, String[] keyRows, double[] bottomWidths, boolean nearestCentre) {
        int rows = keyRows.length + 1;
        double[][] widths = new double[rows][];
        for (int r = 0; r < keyRows.length; r++) {
            widths[r] = new double[keyRows[r].length()];
            Arrays.fill(widths[r], 1);
        }
        widths[rows - 1] = bottomWidths;
        Map<String, List<String[]>> g = new HashMap<>();
        for (int r = 0; r < rows; r++) {                          // Left/Right: plain neighbours, never off the end
            for (int c = 0; c + 1 < widths[r].length; c++) {
                link(g, "g/" + r + "/" + c, "KEY_RIGHT", "g/" + r + "/" + (c + 1));
                link(g, "g/" + r + "/" + (c + 1), "KEY_LEFT", "g/" + r + "/" + c);
            }
        }
        if (nearestCentre) {
            double[][] centre = new double[rows][];
            for (int r = 0; r < rows; r++) {
                double sum = 0;
                for (double w : widths[r]) sum += w;
                double x = (10 - sum) / 2;
                centre[r] = new double[widths[r].length];
                for (int c = 0; c < widths[r].length; c++) { centre[r][c] = x + widths[r][c] / 2; x += widths[r][c]; }
            }
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < widths[r].length; c++) {
                    for (int dir : new int[]{-1, 1}) {
                        int to = r + dir;
                        if (to < 0 || to >= rows) continue;
                        int best = 0;
                        for (int i = 1; i < centre[to].length; i++)
                            if (Math.abs(centre[to][i] - centre[r][c]) < Math.abs(centre[to][best] - centre[r][c])) best = i;
                        link(g, "g/" + r + "/" + c, dir < 0 ? "KEY_UP" : "KEY_DOWN", "g/" + to + "/" + best);
                    }
                }
            }
        } else {
            for (int r = 0; r + 1 < keyRows.length; r++) {
                for (int c = 0; c < keyRows[r].length(); c++) {
                    link(g, "g/" + r + "/" + c, "KEY_DOWN", "g/" + (r + 1) + "/" + c);
                    link(g, "g/" + (r + 1) + "/" + c, "KEY_UP", "g/" + r + "/" + c);
                }
            }
            String lastRow = "g/" + (keyRows.length - 1) + "/0", space = "g/" + keyRows.length + "/0";
            link(g, lastRow, "KEY_DOWN", space);
            link(g, space, "KEY_UP", lastRow);
        }
        Map<Character, List<String>> chars = new HashMap<>();
        for (int r = 0; r < keyRows.length; r++)
            for (int c = 0; c < keyRows[r].length(); c++)
                chars.put(keyRows[r].charAt(c), new ArrayList<>(Arrays.asList("g/" + r + "/" + c)));
        String bottom = "g/" + keyRows.length + "/";
        chars.put(' ', new ArrayList<>(Arrays.asList(bottom + 0)));
        Layout l = new Layout(app, appId, "g/0/0", g, chars, Arrays.asList(bottom + 1), Arrays.asList(bottom + 2), new ArrayList<>());
        for (int r = 0; r < keyRows.length; r++)
            for (int c = 0; c < keyRows[r].length(); c++) l.labels.put("g/" + r + "/" + c, String.valueOf(keyRows[r].charAt(c)));
        String[] names = {"Space", "Delete", "Clear"};
        for (int c = 0; c < 3; c++) l.labels.put(bottom + c, names[c]);
        return l;
    }

    /** Test hook. */
    static Layout layoutFor(String app) { return LAYOUTS.get(app); }

    // ---------------------------------------------------------------- state & worker
    private final Keys tv;
    private long delayMs = 120;
    private boolean armed, busy, submit;
    private String pos, typed = "", target = "", error;
    private long gen;
    private Layout layout;

    private static final class Aborted extends Exception {}

    public Typer(Keys tv) {
        this.tv = tv;
        this.layout = LAYOUTS.get("YouTube");
        String d = System.getenv("TVREMOTE_KEY_DELAY");
        if (d != null) try { delayMs = (long) (Double.parseDouble(d) * 1000); } catch (NumberFormatException ignore) {}
        Thread t = new Thread(this::run, "typist");
        t.setDaemon(true);
        t.start();
    }

    /** Test hook: no pauses between keys. */
    void setDelayMs(long ms) { delayMs = ms; }

    public synchronized JSONObject arm() { return armWith(LAYOUTS.get("YouTube")); }

    /** `app`'s search keyboard is open, highlight on its first key and the box empty: start from here. */
    public synchronized JSONObject arm(String app) throws TvException {
        Layout l = LAYOUTS.get(app);
        if (l == null) throw new TvException("There's no keyboard map for " + app + ".");
        return armWith(l);
    }

    private JSONObject armWith(Layout l) {
        gen++;
        layout = l;
        armed = true; pos = l.home; typed = ""; target = ""; submit = false; error = null;
        notifyAll();
        return status();
    }

    public synchronized void disarm(String why) {
        gen++;
        armed = false; pos = null; submit = false; error = why;
        notifyAll();
    }

    public synchronized void noteManualKey(String key) {
        if (armed && NAV_KEYS.contains(key))
            disarm("You moved the highlight yourself, so the remote lost its place. "
                    + "Put the highlight back on " + layout.homeLabel() + ", with an empty search box, and tap Start.");
    }

    private void requireArmed() throws TvException {
        if (!armed) throw new TvException(error != null ? error
                : "Open " + layout.app + "'s search so the keyboard shows with " + layout.homeLabel() + " highlighted, then tap Start.");
    }

    public synchronized JSONObject setText(String text) throws TvException {
        String low = String.valueOf(text).toLowerCase(Locale.ROOT);
        StringBuilder clean = new StringBuilder(), dropped = new StringBuilder();
        for (int i = 0; i < low.length(); i++) {
            char ch = low.charAt(i);
            if (layout.chars.containsKey(ch)) { if (clean.length() < MAX_TYPED) clean.append(ch); }
            else if (dropped.indexOf(String.valueOf(ch)) < 0) dropped.append(ch);
        }
        requireArmed();
        target = clean.toString();
        notifyAll();
        char[] d = dropped.toString().toCharArray();
        Arrays.sort(d);
        return J.obj("dropped", new String(d), "typing", status());
    }

    public synchronized JSONObject requestSubmit() throws TvException {
        requireArmed();
        if (!layout.search.isEmpty()) {          // others have no Search button: results update as you type
            submit = true;
            notifyAll();
        }
        return J.obj("typing", status());
    }

    public synchronized JSONObject status() {
        return J.obj("app", layout.app, "armed", armed, "busy", busy, "cursor", pos == null ? JSONObject.NULL : layout.labels.get(pos),
                "typed", typed, "error", error == null ? JSONObject.NULL : error);
    }

    synchronized boolean isBusy() { return busy; }

    /** Test hook. */
    synchronized boolean isIdle() { return !busy && (!armed || (typed.equals(target) && !submit)); }
    synchronized boolean isArmed() { return armed; }

    private void run() {
        while (true) {
            long g;
            synchronized (this) {
                try {
                    while (!(armed && (!typed.equals(target) || submit))) wait();
                } catch (InterruptedException e) {
                    return;
                }
                busy = true;
                g = gen;
            }
            try {
                work(g);
            } catch (Aborted ignore) {
                // state was reset; nothing to report
            } catch (TvException e) {
                disarm(e.getMessage());
            } catch (RuntimeException e) {
                disarm("Typing stopped unexpectedly. Put the highlight on the first key, then tap Start.");
            } finally {
                synchronized (this) { busy = false; notifyAll(); }
            }
        }
    }

    private synchronized void live(long g) throws Aborted {
        if (!armed || g != gen) throw new Aborted();
    }

    private void press(String key, long g) throws Aborted, TvException {
        live(g);
        tv.press(key);
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** Moves the highlight to the nearest of nodes. OK presses on the way are page switches. */
    private void goTo(Collection<String> nodes, long g) throws Aborted, TvException {
        String from;
        Layout l;
        synchronized (this) { from = pos; l = layout; }
        for (String[] step : bfs(l.graph, from, nodes)) {
            press(step[0], g);
            synchronized (this) {
                if (g != gen) throw new Aborted();   // reset while the key was in flight: don't overwrite the new state
                pos = step[1];
            }
            sleep((step[0].equals("KEY_ENTER") ? delayMs * 2 : delayMs) * l.pace);   // a page switch redraws the keyboard
        }
    }

    private void enter(long g) throws Aborted, TvException {
        press("KEY_ENTER", g);
        int pace;
        synchronized (this) { pace = layout.pace; }
        sleep(delayMs * 3 / 2 * pace);
    }

    private void work(long g) throws Aborted, TvException {
        Layout l;
        synchronized (this) { l = layout; }
        if (!tv.appVisible(l.appId)) throw new TvException(l.app + " isn't on the TV screen. Open its search page, then tap Start.");
        while (true) {
            String typedNow, targetNow;
            boolean submitNow;
            synchronized (this) {
                if (!armed || g != gen) return;
                typedNow = typed; targetNow = target; submitNow = submit;
            }
            int keep = 0;
            while (keep < Math.min(typedNow.length(), targetNow.length()) && typedNow.charAt(keep) == targetNow.charAt(keep)) keep++;
            String done;
            if (targetNow.isEmpty() && !typedNow.isEmpty() && !l.clear.isEmpty()) {   // box emptied: use CLEAR if there is one
                goTo(l.clear, g); enter(g);
                done = "";
            } else if (typedNow.length() > keep) {                       // a character was deleted: press Del
                goTo(l.delete, g); enter(g);
                done = typedNow.substring(0, typedNow.length() - 1);
            } else if (typedNow.length() < targetNow.length()) {         // a character was added: press its key
                char ch = targetNow.charAt(typedNow.length());
                goTo(l.chars.get(ch), g); enter(g);
                done = typedNow + ch;
            } else if (submitNow) {                                      // all typed: press SEARCH
                goTo(l.search, g); enter(g);
                synchronized (this) {                                    // keyboard is gone; next search must be re-armed
                    if (g == gen) { armed = false; pos = null; typed = ""; target = ""; submit = false; }
                }
                return;
            } else {
                return;
            }
            synchronized (this) {
                if (g != gen) return;
                typed = done;
            }
        }
    }
}
