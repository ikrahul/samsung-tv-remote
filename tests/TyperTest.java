package app.tvremote.core;

/** Offline test of the Java typist against a separately-written simulation of YouTube's keyboard. Never touches a TV. */
public class TyperTest {
    static final String[][] GRID = {
        {"abcdefg", "hijklmn", "opqrstu", "vwxyz-'"},
        {"123&#()", "456@!?:", "789.-_\"", "0/$%+[]"}};
    static final int[] SIDE = {3, 2};          // keys beside the grid: Del/&123/Lang  and  Del/ABC

    /** Physical keyboard model. Any move that leaves it, or a wrong press, is recorded. */
    static class Kbd implements Typer.Keys {
        int page = 0; String kind = "g"; int r = 0, c = 0, i = 0; String btn = "";
        StringBuilder field = new StringBuilder();
        java.util.List<String> bad = new java.util.ArrayList<>();
        boolean submitted, visible = true; int keys = 0;

        public boolean appVisible(String id) { return visible; }

        public synchronized void press(String k) {
            keys++;
            switch (kind) {
                case "g":
                    if (k.equals("KEY_RIGHT")) { if (c < 6) c++; else if (r < SIDE[page]) { kind = "r"; i = r; } else bad.add("RIGHT off grid"); }
                    else if (k.equals("KEY_LEFT")) { if (c > 0) c--; else bad.add("LEFT left the keyboard"); }
                    else if (k.equals("KEY_UP")) { if (r > 0) r--; else bad.add("UP left the keyboard"); }
                    else if (k.equals("KEY_DOWN")) { if (r < 3) r++; else { kind = "b"; btn = c <= 1 ? "space" : (c < 5 ? "clear" : "search"); } }
                    else if (k.equals("KEY_ENTER")) field.append(GRID[page][r].charAt(c));
                    break;
                case "r":
                    if (k.equals("KEY_LEFT")) { kind = "g"; r = i; c = 6; }
                    else if (k.equals("KEY_UP")) { if (i > 0) i--; else bad.add("UP left the keyboard"); }
                    else if (k.equals("KEY_DOWN")) { if (i < SIDE[page] - 1) i++; else bad.add("DOWN left the keyboard"); }
                    else if (k.equals("KEY_ENTER")) {
                        if (i == 0) { if (field.length() > 0) field.setLength(field.length() - 1); }
                        else if (i == 1) page = 1 - page;                    // &123 <-> ABC: page flips, highlight stays
                        else bad.add("pressed Language");
                    }
                    break;
                default:
                    String[] names = {"space", "clear", "search"};
                    int idx = java.util.Arrays.asList(names).indexOf(btn);
                    if (k.equals("KEY_UP")) { kind = "g"; r = 3; c = btn.equals("space") ? 1 : (btn.equals("clear") ? 3 : 6); }
                    else if (k.equals("KEY_RIGHT")) { if (idx < 2) btn = names[idx + 1]; }
                    else if (k.equals("KEY_LEFT")) { if (idx > 0) btn = names[idx - 1]; else bad.add("LEFT left the keyboard"); }
                    else if (k.equals("KEY_ENTER")) {
                        if (btn.equals("space")) field.append(' ');
                        else if (btn.equals("clear")) field.setLength(0);
                        else submitted = true;
                    }
            }
        }
    }

    /** Rows centred over each other; Up/Down go to the nearest centre (tie: left). Leaving it is recorded. */
    static class RowsKbd implements Typer.Keys {
        final String[][] keysAt; final double[][] mid;
        int r = 0, c = 0, keys = 0;
        StringBuilder field = new StringBuilder();
        java.util.List<String> bad = new java.util.ArrayList<>();

        RowsKbd(String[] rows, double[] bottom, double units) {
            int n = rows.length + 1;
            keysAt = new String[n][]; mid = new double[n][];
            for (int y = 0; y < n; y++) {
                keysAt[y] = y < rows.length ? rows[y].split("") : new String[]{"space", "delete", "clear"};
                double[] w = new double[keysAt[y].length];
                double sum = 0;
                for (int x = 0; x < w.length; x++) { w[x] = y < rows.length ? 1 : bottom[x]; sum += w[x]; }
                double at = (units - sum) / 2;
                mid[y] = new double[w.length];
                for (int x = 0; x < w.length; x++) { mid[y][x] = at + w[x] / 2; at += w[x]; }
            }
        }

        public boolean appVisible(String id) { return true; }

        public synchronized void press(String k) {
            keys++;
            if (k.equals("KEY_LEFT") && c > 0) c--;
            else if (k.equals("KEY_RIGHT") && c < keysAt[r].length - 1) c++;
            else if ((k.equals("KEY_UP") && r > 0) || (k.equals("KEY_DOWN") && r < keysAt.length - 1)) {
                double from = mid[r][c];
                r += k.equals("KEY_DOWN") ? 1 : -1;
                int best = 0;
                for (int i = 1; i < mid[r].length; i++) if (Math.abs(mid[r][i] - from) < Math.abs(mid[r][best] - from)) best = i;
                c = best;
            } else if (k.equals("KEY_ENTER")) {
                String key = keysAt[r][c];
                if (key.equals("delete")) { if (field.length() > 0) field.setLength(field.length() - 1); }
                else if (key.equals("clear")) field.setLength(0);
                else field.append(key.equals("space") ? " " : key);
            } else bad.add(k + " at " + keysAt[r][c]);
        }
    }

    /** Hotstar's two pages with gaps; positions measured from photos of the TV. */
    static class HotKbd implements Typer.Keys {
        static final int[][] X = {{343, 440, 537, 636, 735, 836, 937}, {268, 463, 664, 866}};
        static final String[][] ROWS = {{"abcdefg", "hijklmn", "opqrstu", "vwxyz.<"}, {"1234", "5678", "90.<"}};
        static final int[][] BOTTOM = {{555, 911}, {477, 837}};
        int page = 0, r = 0, keys = 0;
        String k = "a";
        StringBuilder field = new StringBuilder();
        java.util.List<String> bad = new java.util.ArrayList<>();
        java.util.Map<String, String> cameFrom = new java.util.HashMap<>();

        java.util.List<Object[]> row(int y) {
            java.util.List<Object[]> out = new java.util.ArrayList<>();
            if (y < ROWS[page].length) {
                for (int c = 0; c < ROWS[page][y].length(); c++)
                    if (ROWS[page][y].charAt(c) != '.') out.add(new Object[]{String.valueOf(ROWS[page][y].charAt(c)), X[page][c]});
            } else {
                out.add(new Object[]{"space", BOTTOM[page][0]});
                out.add(new Object[]{"flip", BOTTOM[page][1]});
            }
            return out;
        }

        public boolean appVisible(String id) { return true; }

        public synchronized void press(String key) {
            keys++;
            java.util.List<Object[]> here = row(r);
            int i = 0;
            while (!here.get(i)[0].equals(k)) i++;
            int x = (Integer) here.get(i)[1], last = ROWS[page].length;
            if (key.equals("KEY_LEFT") && i > 0) k = (String) here.get(i - 1)[0];
            else if (key.equals("KEY_RIGHT") && i < here.size() - 1) k = (String) here.get(i + 1)[0];
            else if (key.equals("KEY_UP") && r == last) {      // as seen on the TV: no memory means the left-most key
                String above = cameFrom.getOrDefault(page + k, (String) row(last - 1).get(0)[0]);
                r = last - 1;
                k = above;
            } else if ((key.equals("KEY_UP") && r > 0) || (key.equals("KEY_DOWN") && r < last)) {
                r += key.equals("KEY_DOWN") ? 1 : -1;
                Object[] best = row(r).get(0);
                for (Object[] o : row(r)) if (Math.abs((Integer) o[1] - x) < Math.abs((Integer) best[1] - x)) best = o;
                String came = k;
                k = (String) best[0];
                if (r == last) cameFrom.put(page + k, came);
            } else if (key.equals("KEY_ENTER")) {
                if (k.equals("flip")) { page = 1 - page; r = ROWS[page].length; }   // same button, that page's bottom row
                else if (k.equals("<")) { if (field.length() > 0) field.setLength(field.length() - 1); }
                else field.append(k.equals("space") ? " " : k);
            } else bad.add(key + " at " + page + " " + k);
        }
    }

    /** Netflix: SPACE and DELETE (row -1) above a 6x6 grid; Down from each lands under its middle. */
    static class NetKbd implements Typer.Keys {
        static final String[] G = {"abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890"};
        int r = 0, c = 0;
        StringBuilder field = new StringBuilder();
        java.util.List<String> bad = new java.util.ArrayList<>();

        public boolean appVisible(String id) { return true; }

        public synchronized void press(String k) {
            int width = r < 0 ? 2 : 6;
            if (k.equals("KEY_LEFT") && c > 0) c--;
            else if (k.equals("KEY_RIGHT") && c < width - 1) c++;
            else if (k.equals("KEY_UP") && r == 0) { r = -1; c = c < 3 ? 0 : 1; }
            else if (k.equals("KEY_UP") && r > 0) r--;
            else if (k.equals("KEY_DOWN") && r < 0) { r = 0; c = c == 0 ? 1 : 4; }
            else if (k.equals("KEY_DOWN") && r < 5) r++;
            else if (k.equals("KEY_ENTER")) {
                if (r >= 0) field.append(G[r].charAt(c));
                else if (c == 0) field.append(' ');
                else if (field.length() > 0) field.setLength(field.length() - 1);
            } else bad.add(k + " at row " + r + " col " + c);
        }
    }

    static int failed = 0;

    static void check(String name, boolean ok, Object detail) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + name + (ok ? "" : "  " + detail));
        if (!ok) failed++;
    }

    static void settle(Typer t) throws Exception {
        long end = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < end) { if (t.isIdle()) { Thread.sleep(20); if (t.isIdle()) return; } Thread.sleep(5); }
        throw new AssertionError("typist did not settle: " + t.status());
    }

    static Typer fresh(Kbd k) { Typer t = new Typer(k); t.setDelayMs(0); t.arm(); return t; }

    public static void main(String[] a) throws Exception {
        Kbd k = new Kbd(); Typer t = fresh(k);
        t.setText("hello world"); settle(t);
        check("types 'hello world' (letters + space)", k.field.toString().equals("hello world"), k.field);
        t.setText("hello word"); settle(t);
        check("edit: delete middle chars, retype", k.field.toString().equals("hello word"), k.field);
        t.setText("Hello Word-Test's"); settle(t);
        check("uppercase folded; '-' and apostrophe typed", k.field.toString().equals("hello word-test's"), k.field);

        k = new Kbd(); t = fresh(k);
        t.setText("esp32"); settle(t);
        check("'esp32': letters then digits (symbols page)", k.field.toString().equals("esp32") && k.page == 1, k.field + " page " + k.page);
        t.setText("esp32 g9"); settle(t);
        check("space, a letter (back to letters), a digit", k.field.toString().equals("esp32 g9"), k.field);
        t.setText("esp32 g"); settle(t);
        check("backspace on the symbols page", k.field.toString().equals("esp32 g"), k.field);
        t.setText("x7 $5 (a)"); settle(t);
        check("mixed letters, digits, symbols, space", k.field.toString().equals("x7 $5 (a)"), k.field);
        check("never left the keyboard / wrong key", k.bad.isEmpty(), k.bad);

        k = new Kbd(); t = fresh(k);
        t.setText("0123456789"); settle(t);
        check("every digit", k.field.toString().equals("0123456789"), k.field);
        k = new Kbd(); t = fresh(k);
        String sym = "&#()@!?:._\"/$%+[]-";
        t.setText(sym); settle(t);
        check("every symbol on the page", k.field.toString().equals(sym), k.field);
        check("no wrong keys typing them all", k.bad.isEmpty(), k.bad);

        k = new Kbd(); t = fresh(k);
        org.json.JSONObject r = t.setText("ab,c;d"); settle(t);
        check("unsupported characters dropped and reported", k.field.toString().equals("abcd") && r.getString("dropped").equals(",;"), k.field + " " + r);

        k = new Kbd(); t = fresh(k);
        t.setText("abc9"); settle(t);
        t.setText(""); settle(t);
        check("empty phone box -> CLEAR (from the symbols page)", k.field.length() == 0, k.field);
        t.setText("x7 qq"); settle(t);
        check("typing works after CLEAR", k.field.toString().equals("x7 qq") && k.bad.isEmpty(), k.field + " " + k.bad);
        for (String s : new String[]{"m", "mo", "mov", "movi", "movie", "movi", "movie 2", "movie 20", "movie 2024"}) t.setText(s);
        settle(t);
        check("rapid typing converges on the last text", k.field.toString().equals("movie 2024"), k.field);
        t.requestSubmit();
        long end = System.currentTimeMillis() + 10_000;
        while (t.isArmed() && System.currentTimeMillis() < end) Thread.sleep(10);
        check("submit presses SEARCH, then disarms", k.submitted && k.btn.equals("search") && !t.isArmed(), k.submitted + " " + k.btn);
        try { t.setText("x"); check("typing refused when not armed", false, ""); } catch (TvException e) { check("typing refused when not armed", true, ""); }

        k = new Kbd(); t = fresh(k);
        t.noteManualKey("KEY_VOLUP"); check("volume key keeps it armed", t.isArmed(), "");
        t.noteManualKey("KEY_DOWN"); check("D-pad key disarms it", !t.isArmed(), "");

        k = new Kbd(); k.visible = false; t = fresh(k); t.setText("abc"); Thread.sleep(400);
        check("YouTube not on screen -> no keys, disarmed", k.keys == 0 && !t.isArmed(), k.keys);

        k = new Kbd(); t = fresh(k); t.setText("abc"); settle(t);
        check("'abc' costs the minimum 5 key presses", k.keys == 5, k.keys);

        for (String app : new String[]{"Prime Video", "Couch TV"}) {
            RowsKbd rk = app.equals("Prime Video")
                    ? new RowsKbd(new String[]{"abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890"}, new double[]{2, 2, 2}, 6)
                    : new RowsKbd(new String[]{"qwertyuiop", "asdfghjkl", "zxcvbnm", "1234567890"}, new double[]{4, 3, 3}, 10);
            Typer ty = new Typer(rk); ty.setDelayMs(0); ty.arm(app);
            String every = "abcdefghijklmnopqrstuvwxyz 0123456789";
            ty.setText(every); settle(ty);
            check(app + ": every letter, digit and space", rk.field.toString().equals(every) && rk.bad.isEmpty(), rk.field + " " + rk.bad);
            ty.setText("avengers 2"); settle(ty); ty.setText("avenger"); settle(ty);
            check(app + ": backspace uses the Delete button", rk.field.toString().equals("avenger") && rk.bad.isEmpty(), rk.field + " " + rk.bad);
            ty.setText(""); settle(ty); ty.setText("9 to 5"); settle(ty);
            check(app + ": CLEAR, then type again", rk.field.toString().equals("9 to 5") && rk.bad.isEmpty(), rk.field + " " + rk.bad);
            int keys = rk.keys; ty.requestSubmit(); Thread.sleep(200);
            check(app + ": Enter presses nothing and stays ready", rk.keys == keys && ty.isArmed(), rk.keys - keys);
            ty.noteManualKey("KEY_RIGHT");
            check(app + ": manual D-pad stops it", !ty.isArmed(), "");
        }

        {
            HotKbd hk = new HotKbd(); Typer ty = new Typer(hk); ty.setDelayMs(0); ty.arm("Hotstar");
            String every = "abcdefghijklmnopqrstuvwxyz 0123456789";
            ty.setText(every); settle(ty);
            check("Hotstar: every letter, space and digit", hk.field.toString().equals(every) && hk.bad.isEmpty(), hk.field + " " + hk.bad);
            ty.setText("a1 b2 c3 z9"); settle(ty); ty.setText("a1 b2"); settle(ty);
            check("Hotstar: page switching and backspace", hk.field.toString().equals("a1 b2") && hk.bad.isEmpty(), hk.field + " " + hk.bad);
            ty.setText(""); settle(ty); ty.setText("hi 90"); settle(ty);
            check("Hotstar: empty (no Clear key), then type again", hk.field.toString().equals("hi 90") && hk.bad.isEmpty(), hk.field + " " + hk.bad);
        }

        {
            NetKbd nk = new NetKbd(); Typer ty = new Typer(nk); ty.setDelayMs(0); ty.arm("Netflix");
            String every = "abcdefghijklmnopqrstuvwxyz 0123456789";
            ty.setText(every); settle(ty);
            check("Netflix: every letter, space and digit", nk.field.toString().equals(every) && nk.bad.isEmpty(), nk.field + " " + nk.bad);
            ty.setText("the crown 2"); settle(ty); ty.setText("the crown"); settle(ty);
            check("Netflix: edit and backspace", nk.field.toString().equals("the crown") && nk.bad.isEmpty(), nk.field + " " + nk.bad);
            ty.setText(""); settle(ty); ty.setText("f1 d"); settle(ty);
            check("Netflix: empty (no Clear key), then type again", nk.field.toString().equals("f1 d") && nk.bad.isEmpty(), nk.field + " " + nk.bad);
        }

        System.exit(failed == 0 ? 0 : 1);
    }
}
