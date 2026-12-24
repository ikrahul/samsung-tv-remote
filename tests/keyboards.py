"""Simulated on-screen keyboards of the TV's apps, as observed on a real TV (BU8000).

They share no code with the remote's own maps, so a mistake in one shows up against the other. Every key press that would
leave the keyboard is recorded in `escaped`.
"""

GRID = {"abc": ["abcdefg", "hijklmn", "opqrstu", "vwxyz-'"],
        "sym": ["123&#()", "456@!?:", '789.-_"', "0/$%+[]"]}
SIDE = {"abc": 3, "sym": 2}   # keys beside the grid: Del/&123/Lang  and  Del/ABC


class FakeKeyboard:
    """YouTube's keyboard as observed on the TV. Any move that leaves it is recorded as an escape."""

    def __init__(self):
        self.page, self.pos = "abc", ("g", 0, 0)
        self.field, self.escaped, self.submitted, self.keys = "", [], False, 0

    def press(self, key):
        self.keys += 1
        k, p, page = key, self.pos, self.page
        if p[0] == "g":
            _, r, c = p
            if k == "KEY_RIGHT":
                self.pos = ("g", r, c + 1) if c < 6 else (("r", r) if r < SIDE[page] else self._escape(key))
            elif k == "KEY_LEFT":
                self.pos = ("g", r, c - 1) if c > 0 else self._escape(key)
            elif k == "KEY_UP":
                self.pos = ("g", r - 1, c) if r > 0 else self._escape(key)
            elif k == "KEY_DOWN":
                self.pos = ("g", r + 1, c) if r < 3 else (("b", "space") if c in (0, 1) else ("b", "clear" if c < 5 else "search"))
            elif k == "KEY_ENTER":
                self.field += GRID[page][r][c]
        elif p[0] == "r":
            i = p[1]
            if k == "KEY_LEFT":
                self.pos = ("g", i, 6)
            elif k == "KEY_UP":
                self.pos = ("r", i - 1) if i > 0 else self._escape(key)
            elif k == "KEY_DOWN":
                self.pos = ("r", i + 1) if i < SIDE[page] - 1 else self._escape(key)
            elif k == "KEY_ENTER":
                if i == 0:
                    self.field = self.field[:-1]
                elif i == 1:                       # &123 <-> ABC: page flips, highlight stays put
                    self.page = "sym" if page == "abc" else "abc"
                else:
                    self.escaped.append("pressed the Language key")
        elif p[0] == "b":
            names = ["space", "clear", "search"]
            i = names.index(p[1])
            if k == "KEY_UP":
                self.pos = ("g", 3, 1) if p[1] == "space" else ("g", 3, 3 if p[1] == "clear" else 6)
            elif k == "KEY_RIGHT":
                self.pos = ("b", names[i + 1]) if i < 2 else p
            elif k == "KEY_LEFT":
                self.pos = ("b", names[i - 1]) if i > 0 else self._escape(key)
            elif k == "KEY_ENTER":
                if p[1] == "space":
                    self.field += " "
                elif p[1] == "clear":
                    self.field = ""                # (assumes CLEAR keeps the current page)
                else:
                    self.submitted = True

    def _escape(self, key):
        self.escaped.append(f"{key} from {self.page}{self.pos} left the keyboard")
        return self.pos


class FakeTV:
    def __init__(self):
        self.kb = FakeKeyboard()

    def _press(self, key):
        self.kb.press(key)

    def app_visible(self, _):
        return True


class RowsKeyboard(FakeTV):
    """Rows centred over each other; Up/Down go to the nearest centre (tie: left). Leaving it is recorded."""

    def __init__(self, rows, bottom, units):
        self.rows = [[(ch, 1) for ch in r] for r in rows] + [list(zip(("space", "delete", "clear"), bottom))]
        self.mid = []
        for row in self.rows:
            x, line = (units - sum(w for _, w in row)) / 2, []
            for _, w in row:
                line.append(x + w / 2)
                x += w
            self.mid.append(line)
        self.r = self.c = self.keys = 0
        self.field, self.escaped = "", []

    def _press(self, key):
        self.keys += 1
        r, c = self.r, self.c
        if key == "KEY_LEFT" and c > 0:
            self.c -= 1
        elif key == "KEY_RIGHT" and c < len(self.rows[r]) - 1:
            self.c += 1
        elif (key == "KEY_UP" and r > 0) or (key == "KEY_DOWN" and r < len(self.rows) - 1):
            self.r += 1 if key == "KEY_DOWN" else -1
            self.c = min(range(len(self.mid[self.r])), key=lambda i: (abs(self.mid[self.r][i] - self.mid[r][c]), i))
        elif key == "KEY_ENTER":
            k = self.rows[r][c][0]
            self.field = self.field[:-1] if k == "delete" else "" if k == "clear" else self.field + (" " if k == "space" else k)
        else:
            self.escaped.append(f"{key} at {self.rows[r][c][0]}")


class HotstarKeyboard(FakeTV):
    X = {"abc": [343, 440, 537, 636, 735, 836, 937], "num": [268, 463, 664, 866]}
    ROWS = {"abc": ["abcdefg", "hijklmn", "opqrstu", "vwxyz.<"], "num": ["1234", "5678", "90.<"]}
    BOTTOM = {"abc": [("space", 555), ("flip", 911)], "num": [("space", 477), ("flip", 837)]}

    def __init__(self):
        self.page, self.r, self.k = "abc", 0, "a"
        self.field, self.escaped, self.keys = "", [], 0
        self.came_from = {}          # (page, button) -> key above it that we last came down from

    def row(self, r):
        rows = self.ROWS[self.page]
        return ([(ch, self.X[self.page][c]) for c, ch in enumerate(rows[r]) if ch != "."] if r < len(rows) else self.BOTTOM[self.page])

    def _press(self, key):
        self.keys += 1
        here = self.row(self.r)
        i = [n for n, _ in here].index(self.k)
        x, last = here[i][1], len(self.ROWS[self.page])
        if key == "KEY_LEFT" and i > 0:
            self.k = here[i - 1][0]
        elif key == "KEY_RIGHT" and i < len(here) - 1:
            self.k = here[i + 1][0]
        elif key == "KEY_UP" and self.r == last:       # as seen on the TV: no memory means the left-most key
            above = self.came_from.get((self.page, self.k), self.row(last - 1)[0][0])
            self.r, self.k = last - 1, above
        elif (key == "KEY_UP" and self.r > 0) or (key == "KEY_DOWN" and self.r < last):
            self.r += 1 if key == "KEY_DOWN" else -1
            came, self.k = self.k, min(self.row(self.r), key=lambda kx: abs(kx[1] - x))[0]
            if self.r == last:
                self.came_from[(self.page, self.k)] = came
        elif key == "KEY_ENTER":
            if self.k == "flip":
                self.page = "num" if self.page == "abc" else "abc"
                self.r = len(self.ROWS[self.page])      # stays on the same button, on that page's bottom row
            elif self.k == "<":
                self.field = self.field[:-1]
            else:
                self.field += " " if self.k == "space" else self.k
        else:
            self.escaped.append(f"{key} at {self.page} {self.k}")


class NetflixKeyboard(FakeTV):
    GRID = ["abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890"]

    def __init__(self):
        self.r, self.c = 0, 0          # r == -1 is the SPACE (c=0) / DELETE (c=1) row
        self.field, self.escaped, self.keys = "", [], 0

    def _press(self, key):
        self.keys += 1
        r, c = self.r, self.c
        width = 2 if r < 0 else 6
        if key == "KEY_LEFT" and c > 0:
            self.c -= 1
        elif key == "KEY_RIGHT" and c < width - 1:
            self.c += 1
        elif key == "KEY_UP" and r == 0:
            self.r, self.c = -1, 0 if c < 3 else 1
        elif key == "KEY_UP" and r > 0:
            self.r -= 1
        elif key == "KEY_DOWN" and r < 0:
            self.r, self.c = 0, 1 if c == 0 else 4      # the key under the middle (b seen on the TV)
        elif key == "KEY_DOWN" and r < 5:
            self.r += 1
        elif key == "KEY_ENTER":
            if r < 0:
                self.field = self.field + " " if c == 0 else self.field[:-1]
            else:
                self.field += self.GRID[r][c]
        else:
            self.escaped.append(f"{key} at row {r} col {c}")


MAKE = {"Prime Video": lambda: RowsKeyboard(["abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890"], (2, 2, 2), 6),
        "Couch TV": lambda: RowsKeyboard(["qwertyuiop", "asdfghjkl", "zxcvbnm", "1234567890"], (4, 3, 3), 10)}
