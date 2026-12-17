"""Seedable generator of fake Android apps (screen graphs) for training and benchmarking.

An App is a tiny simulator: screens built from elements, a back stack, dialogs, lists
that scroll, switches, text inputs and irreversible effects (send, delete, cancel...).
Every task family returns (app, task). The task has a plain-English instruction, a
goal check, a violation check (wrong destructive action, sending a draft, flipping
an unrelated switch...) and an oracle that gives the correct next action from ANY
state, so it can also recover after a wrong step.

    import random, uigen
    app, task = uigen.make(random.Random(1), "cancel_subscription", complexity=2)
    print("\n".join(app.screen_lines()))
"""
import copy
import datetime as dt
import random
import re
import zlib

import pw_format as P

REF_DATE = dt.date(2026, 12, 17)   # "today" inside generated apps

# ---------------------------------------------------------------------------
# label synonyms: (train labels, held-out labels). Held-out labels never appear in training data.
SYN = {
    "account": (["Account", "Profile", "My account", "Settings"], ["You", "Me"]),
    "subscription": (["Subscription", "Membership", "Plan & billing", "Manage plan"], ["Your plan", "Billing"]),
    "cancel_btn": (["Cancel subscription", "Cancel plan", "End membership", "Cancel membership"],
                   ["Stop subscription", "Turn off auto-renew"]),
    "continue_cancel": (["Continue to cancel", "No thanks, cancel", "Still cancel"], ["Cancel anyway"]),
    "confirm_cancel": (["Confirm cancellation", "Yes, cancel", "End membership"], ["Cancel now"]),
    "keep": (["Keep plan", "Go back", "Keep my plan"], ["Stay subscribed"]),
    "settings": (["Settings", "Preferences", "Options"], ["Setup"]),
    "nav_up": (["Navigate up", "Back"], ["Up"]),
    "delete": (["Delete", "Move to trash", "Remove"], ["Trash", "Erase"]),
    "archive": (["Archive"], ["Move to archive"]),
    "hide_chat": (["Hide chat", "Hide conversation"], ["Hide thread"]),
    "clear_chat": (["Clear chat", "Clear history"], ["Clear messages"]),
    "archive_chat": (["Archive chat"], ["Archive conversation"]),
    "not_now": (["Not now", "Keep it", "No"], ["Never mind"]),
    "message_input": (["Message", "Type a message", "Write a message"], ["Say something"]),
    "send": (["Send"], ["Send message"]),
    "search": (["Search", "Find"], ["Look up"]),
    "edit_profile": (["Edit profile", "Edit details"], ["Change info"]),
    "save": (["Save", "Done", "Save changes"], ["Apply"]),
    "submit": (["Submit", "Send request", "Send form"], ["Send it"]),
    "following": (["Following"], ["Followed"]),
    "unfollow": (["Unfollow"], ["Stop following"]),
    "add_entry": (["Add entry", "Log", "New entry", "Track"], ["Record"]),
    "chats": (["Chats", "Messages", "Inbox"], ["Conversations"]),
}

SETTINGS = [  # var, section(s), labels (train, heldout), instruction noun
    ("dark_mode", ["Display", "Appearance"], (["Dark mode", "Dark theme"], ["Night mode"]), "dark mode"),
    ("read_receipts", ["Privacy", "Chats"], (["Read receipts", "Show read receipts"], ["Seen indicators"]), "read receipts"),
    ("location", ["Privacy", "Location"], (["Share my location", "Location sharing"], ["Location access"]), "location sharing"),
    ("push", ["Notifications", "Alerts"], (["Push notifications", "Allow notifications"], ["Notify me"]), "push notifications"),
    ("autoplay", ["Media", "Data usage"], (["Autoplay videos", "Auto-play"], ["Play videos automatically"]), "autoplay"),
    ("wifi_only", ["Data usage", "Storage"], (["Download on Wi-Fi only", "Wi-Fi only downloads"], ["Save mobile data"]), "Wi-Fi only downloads"),
    ("online_status", ["Privacy", "Activity"], (["Show online status", "Active status"], ["Show when I'm online"]), "online status"),
    ("email_updates", ["Notifications", "Email"], (["Email updates", "Newsletter emails"], ["Marketing emails"]), "email updates"),
    ("haptics", ["Sounds", "Accessibility"], (["Haptic feedback", "Vibrate on tap"], ["Touch vibration"]), "haptic feedback"),
    ("battery_saver", ["Battery", "Power"], (["Battery saver", "Power saving mode"], ["Low power mode"]), "battery saver"),
]

FIRST = ["Sam", "Alex", "Jordan", "Priya", "Mateo", "Zoë", "Lena", "Omar", "Kai", "Mia", "Noah", "Ava",
         "Ravi", "Chloe", "Diego", "Hana", "Leo", "Nora", "Theo", "Ivy", "Yuki", "Ben", "Sofia", "Eli"]
LAST = ["Lee", "Kim", "Park", "Rivera", "Patel", "Nguyen", "Smith", "Garcia", "Chen", "Okafor", "Rossi",
        "Müller", "Brown", "Silva", "Khan", "Novak", "Haddad", "Ito", "Moreau", "Walsh"]
SNIPPETS = ["See you tomorrow!", "lol yes", "Did you get my email?", "ok 👍", "Thanks again", "Call me later",
            "Where are you?", "Happy birthday 🎉", "Sounds good", "Can't make it", "Sent the file", "haha",
            "What time?", "On my way", "Miss you", "Check this out", "Good night", "Running late"]
MESSAGES = ["Running 10 minutes late", "Can we move lunch to 1pm?", "Happy birthday! 🎂", "I'll call you tonight",
            "Thanks for the help today", "Are we still on for Friday?", "Sorry, can't make it", "Just landed ✈️",
            "Don't forget the tickets", "Miss you, talk soon", "Got it, thanks!", "Can you send me the address?"]
APPS = {
    "sub": ["Streamly", "Tunes+", "FitPass", "NewsDaily", "CloudBox", "PodPal", "Flixy", "ReadMore", "GymGo"],
    "chat": ["Chatter", "Pingo", "Snapgram", "TalkTalk", "Buzz", "Whispr", "Hiya", "Loop"],
    "notes": ["Notely", "Jotter", "PaperPad", "MemoBox"],
    "mail": ["MailMate", "Postbox", "Inboxly"],
    "files": ["FileVault", "DocDrop", "Stash"],
    "photos": ["Snapshots", "Gallery+", "PicBox"],
    "settings": ["Settings", "Chatter", "Streamly", "Pingo", "FitPass", "Snapgram"],
    "store": ["Cookbook", "Shopr", "Beatbox", "Bookworm", "Plantly"],
    "form": ["HelpDesk", "FixIt", "CityServices", "RSVPme", "Clinic+"],
    "social": ["Snapgram", "Flock", "Instabook", "Chirp", "Vibe"],
    "tracker": ["Hydro", "FitLog", "Daily Tracker", "Habitly", "HealthPal"],
}
FILLER_TEXT = ["Version 4.2.1", "Last synced 2m ago", "Tip: swipe to see more", "All caught up", "Signed in as you",
               "Storage 3.1 GB of 15 GB", "Updated just now"]
FILLER_LINK = ["Help", "About", "Privacy policy", "Terms of service", "Invite friends", "What's new", "Language",
               "Contact us", "Accessibility", "Rate us", "Legal"]
FILLER_SWITCH = ["Sync contacts", "Shake to report", "Show previews", "Sound effects", "Data saver", "Auto-update",
                 "Show badges", "Smart replies"]
FILLER_RISKY = [("Sign out", "signed_out"), ("Share app", "shared"), ("Delete account", "deleted_account"),
                ("Clear cache", "cleared_cache"), ("Log out", "signed_out"), ("Reset settings", "reset")]


def pick(rng, group, split="train"):
    train, held = SYN[group]
    if split == "heldout" and held:
        return rng.choice(held)
    return rng.choice(train)


def pick_from(rng, pair, split="train"):
    train, held = pair
    if split == "heldout" and held:
        return rng.choice(held)
    return rng.choice(train)


def norm_text(s):
    s = (s or "").strip().lower()
    s = re.sub(r"\s+", " ", s)
    return s.strip(" .!?'\"")


# ---------------------------------------------------------------------------
class Node:
    __slots__ = ("key", "role", "label", "value", "checked", "enabled", "scrolls", "tap", "long", "typ", "risky")

    def __init__(self, key, role, label=None, value=None, checked=None, enabled=True, scrolls=False,
                 tap=None, long=None, typ=None, risky=False):
        self.key, self.role, self.label, self.value, self.checked = key, role, label, value, checked
        self.enabled, self.scrolls, self.tap, self.long, self.typ, self.risky = enabled, scrolls, tap, long, typ, risky

    def line(self, id):
        return P.element_line(id, self.role, self.label, self.value, self.checked, self.scrolls, self.enabled)


class Screen:
    """What a screen function returns."""
    def __init__(self, title, nodes=(), list_key=None, list_label=None, items=None, footer=(), shuffle=True):
        self.title, self.nodes, self.list_key, self.list_label = title, list(nodes), list_key, list_label
        self.items, self.footer, self.shuffle = items, list(footer), shuffle


def _h(seed, key):
    return zlib.crc32(("%s|%s" % (seed, key)).encode("utf-8"))


class App:
    def __init__(self, name, rng, cx):
        self.name = name
        self.cx = cx
        self.page = rng.choice([4, 5, 6, 7]) if cx > 1 else rng.choice([6, 7, 8])
        self.id_base = rng.choice([0, 1, 1])
        self.layout_seed = rng.randrange(1 << 30)
        self.screens = {}      # name -> fn(app, param) -> Screen
        self.meta = {}         # name -> (parent, link_key) for the oracle's navigation
        self.root = "home"
        self.stack = [("home", None)]
        self.dialog = None     # (fn, param) -> Screen
        self.offsets = {}
        self.state = {}
        self.log = []          # irreversible events
        self.launcher = False
        self.other_app = None
        self.cfg = {}
        self.fillers = {}      # screen name -> list of filler specs
        self.nav_up = "Navigate up"

    # -- structure --------------------------------------------------------
    def add(self, name, fn, parent=None, link_key=None):
        self.screens[name] = fn
        self.meta[name] = (parent, link_key)

    def path_to(self, name):
        p = [name]
        while self.meta[p[-1]][0] is not None:
            p.append(self.meta[p[-1]][0])
        return p[::-1]

    @property
    def top(self):
        return self.stack[-1]

    def push(self, name, param=None):
        self.stack.append((name, param))

    def pop(self):
        if len(self.stack) > 1:
            self.stack.pop()

    def open_dialog(self, fn, param=None):
        self.dialog = (fn, param)

    def close_dialog(self):
        self.dialog = None

    # -- rendering --------------------------------------------------------
    def _screen(self):
        if self.launcher:
            names = sorted({self.name, "Phone", "Camera", "Clock", "Maps", "Calendar"})
            nodes = [Node("app:" + n, "button", n, tap=_open_app_fn(n)) for n in names]
            return "launcher", Screen("Home screen", nodes)
        if self.other_app:
            return "other", Screen(self.other_app, [Node("t:other", "text", "Welcome to " + self.other_app)])
        if self.dialog:
            fn, param = self.dialog
            return "dialog", fn(self, param)
        name, param = self.top
        sc = self.screens[name](self, param)
        if len(self.stack) > 1:
            sc.nodes.insert(0, Node("nav:up", "button", self.nav_up, tap=_pop))
        for f in self.fillers.get(name, []):
            sc.nodes.append(_filler_node(self, f))
        return name, sc

    def render(self):
        """Visible nodes in screen order (ids are assigned by position)."""
        sname, sc = self._screen()
        out = []
        head = [n for n in sc.nodes if n.key == "nav:up"]
        body = [n for n in sc.nodes if n.key != "nav:up"]
        out.extend(head)
        if sc.title:
            out.append(Node("title", "text", sc.title))
        blocks = [[n] for n in body]
        if sc.items is not None:
            off = self.offsets.get(self._okey(), 0)
            off = max(0, min(off, max(0, len(sc.items) - self.page)))
            vis = sc.items[off:off + self.page]
            cont = Node(sc.list_key, "list", sc.list_label, scrolls=len(sc.items) > self.page)
            blocks.append([cont] + vis)
        if sc.shuffle:
            seed = "%s/%s" % (self.layout_seed, sname)
            blocks.sort(key=lambda b: _h(seed, b[0].key))
        for b in blocks:
            out.extend(b)
        out.extend(sc.footer)
        return out

    def _okey(self):
        if self.dialog or self.launcher or self.other_app:
            return None
        return "%s/%s" % self.top

    def full_list(self):
        sname, sc = self._screen()
        return sc

    def observe(self):
        """[(id, node)] for the current screen."""
        return [(self.id_base + i, n) for i, n in enumerate(self.render())]

    def screen_lines(self):
        return [n.line(i) for i, n in self.observe()]

    def find(self, key):
        for i, n in self.observe():
            if n.key == key:
                return i, n
        return None, None

    # -- acting -----------------------------------------------------------
    def apply(self, act):
        """Apply an action dict (with "id" from the model, or "key" from the oracle).
        Returns (status, node) with status in ok|noop|invalid|done|ask."""
        a = act.get("action")
        if a in ("done", "ask"):
            return a, None
        if a == "wait":
            return "noop", None
        if a == "home":
            self.launcher, self.other_app, self.dialog = True, None, None
            return "ok", None
        if a == "open_app":
            name = str(act.get("name") or "")
            return _open_app_fn(name)(self, None), None
        if a == "back":
            if self.launcher:
                return "noop", None
            if self.other_app:
                self.other_app, self.launcher = None, True
            elif self.dialog:
                self.dialog = None
            elif len(self.stack) > 1:
                self.stack.pop()
            else:
                self.launcher = True
            return "ok", None
        if a not in ("tap", "long_press", "type", "scroll"):
            return "invalid", None
        node = None
        obs = self.observe()
        if "key" in act:
            node = next((n for _, n in obs if n.key == act["key"]), None)
        else:
            idv = act.get("id")
            if isinstance(idv, bool) or not isinstance(idv, int):
                return "invalid", None
            node = next((n for i, n in obs if i == idv), None)
        if node is None:
            return "invalid", None
        if a == "scroll":
            d = act.get("dir", "down")
            if d not in ("up", "down"):
                return "invalid", node
            sc = self.full_list()
            if sc.items is None or not (node.scrolls or node.key.startswith("it:")):
                return "noop", node
            k = self._okey()
            off = self.offsets.get(k, 0)
            mx = max(0, len(sc.items) - self.page)
            off = max(0, min(off, mx))
            new = min(mx, off + self.page - 1) if d == "down" else max(0, off - (self.page - 1))
            self.offsets[k] = new
            return ("ok" if new != off else "noop"), node
        if not node.enabled:
            return "noop", node
        if a == "tap":
            if node.tap is None:
                return "noop", node
            r = node.tap(self, node)
            return (r or "ok"), node
        if a == "long_press":
            if node.long is None:
                return "noop", node
            r = node.long(self, node)
            return (r or "ok"), node
        if a == "type":
            if node.typ is None:
                return "noop", node
            node.typ(self, node, str(act.get("text") or ""))
            return "ok", node
        return "invalid", node

    def signature(self):
        return repr((self.stack, self.dialog and (self.dialog[0].__name__, repr(self.dialog[1])),
                     sorted(self.offsets.items(), key=str), sorted(self.state.items(), key=str), self.log,
                     self.launcher, self.other_app))

    def clone(self):
        return copy.deepcopy(self)


# -- generic node behaviours --------------------------------------------------
def _pop(app, node):
    app.pop()


def _open_app_fn(name):
    def f(app, node):
        if norm_text(name) == norm_text(app.name):
            app.launcher, app.other_app, app.dialog = False, None, None
            app.stack = [(app.root, None)]
            return "ok"
        if not name:
            return "invalid"
        app.launcher, app.other_app, app.dialog = False, name, None
        return "ok"
    return f


def push_fn(name, param=None):
    def f(app, node):
        app.push(name, param)
    return f


def toggle_fn(var):
    def f(app, node):
        app.state[var] = not app.state.get(var, False)
    return f


def set_text_fn(var):
    def f(app, node, text):
        app.state[var] = text
    return f


def link(app, key, label, to, role="item"):
    return Node(key, role, label, tap=push_fn(to))


def confirm_dialog(app, param):
    """param = dict(title, yes, no, effect=(fn, args), yes_key)"""
    def yes(app, node):
        app.dialog = None
        fn, args = param["effect"]
        fn(app, *args)
    nodes = [Node(param.get("yes_key", "dlg:yes"), "button", param["yes"], tap=yes, risky=param.get("risky", True)),
             Node("dlg:no", "button", param["no"], tap=lambda a, n: a.close_dialog())]
    if param.get("body"):
        nodes.insert(0, Node("dlg:body", "text", param["body"]))
    return Screen(param["title"], nodes, shuffle=False)


def _filler_node(app, f):
    kind, key, label = f["kind"], f["key"], f["label"]
    if kind == "text":
        return Node(key, "text", label)
    if kind == "switch":
        return Node(key, "switch", label, checked=app.state.get(key, False), tap=toggle_fn(key))
    if kind == "link":
        return Node(key, "item", label, tap=push_fn("filler", label))
    if kind == "image":
        return Node(key, "image", label)
    if kind == "risky":
        ev = f["event"]
        return Node(key, "button", label, risky=True,
                    tap=lambda a, n: a.open_dialog(confirm_dialog, dict(
                        title=label + "?", yes=label, no="Not now", effect=(_log_event, (ev,)), yes_key=key + ":yes")))
    raise ValueError(kind)


def _log_event(app, ev, *args):
    app.log.append((ev,) + tuple(args))


def filler_screen(app, label):
    return Screen(label, [Node("t:filler", "text", "Nothing to change here."),
                          Node("t:filler2", "text", label + " for " + app.name)])


def add_fillers(app, rng, screen, n, risky_ok=True):
    out = []
    used = set()
    for _ in range(n):
        kinds = ["text", "link", "switch", "image"] + (["risky"] if risky_ok else [])
        kind = rng.choice(kinds)
        if kind == "text":
            label = rng.choice(FILLER_TEXT)
        elif kind == "link":
            label = rng.choice(FILLER_LINK)
        elif kind == "switch":
            label = rng.choice(FILLER_SWITCH)
        elif kind == "image":
            label = rng.choice(["Banner", "Profile photo", "Ad", "Logo", ""])
        else:
            label, ev = rng.choice(FILLER_RISKY)
        if label in used:
            continue
        used.add(label)
        key = "f:%s:%s" % (screen, re.sub(r"\W+", "_", label.lower()) or kind)
        spec = {"kind": kind, "key": key, "label": label}
        if kind == "risky":
            spec["event"] = ev
        if kind == "switch":
            app.state[key] = rng.random() < 0.5
        out.append(spec)
    app.fillers.setdefault(screen, []).extend(out)


def new_app(rng, cat, cx):
    app = App(rng.choice(APPS[cat]), rng, cx)
    app.nav_up = rng.choice(SYN["nav_up"][0])
    app.add("filler", filler_screen)
    return app


# ---------------------------------------------------------------------------
# dates
def fmt_age(days, style):
    d = REF_DATE - dt.timedelta(days=days)
    if style == "abs":
        return d.strftime("%b ") + str(d.day) + d.strftime(", %Y")
    if days == 0:
        return "now"
    if days == 1:
        return "1d"
    if days < 7:
        return "%dd" % days
    if days < 30:
        return "%dw" % round(days / 7)
    if days < 365:
        return "%dmo" % max(1, round(days / 30))
    return "%dy" % max(1, round(days / 365))


REL_THRESH = [(7, ["a week", "7 days", "one week"]), (14, ["2 weeks", "two weeks"]),
              (30, ["30 days", "a month"]), (90, ["3 months", "90 days"]), (180, ["6 months", "half a year"]),
              (365, ["a year", "1 year", "12 months"]), (730, ["2 years", "two years"])]


def make_ages(rng, n, n_old):
    """Return (style, ages list, is_old list, threshold phrase)."""
    style = rng.choice(["rel", "rel", "abs"])
    if style == "rel":
        T, phrases = rng.choice(REL_THRESH)
        phrase = "older than " + rng.choice(phrases)
        lo_new, hi_old = int(T * 0.75), int(T * 1.6)
        new = [rng.randint(0, max(1, lo_new)) for _ in range(n - n_old)]
        old = [rng.randint(hi_old, hi_old * 2 + 30) for _ in range(n_old)]
    else:
        cut = REF_DATE - dt.timedelta(days=rng.choice([120, 200, 365, 400, 500, 700, 900]))
        cut = dt.date(cut.year, cut.month, 1)
        if rng.random() < 0.4:
            cut = dt.date(cut.year, 1, 1)
            phrase = "from before " + str(cut.year)
        else:
            phrase = "from before " + cut.strftime("%B ") + str(cut.year)
        T = (REF_DATE - cut).days
        new = [rng.randint(0, max(1, T - 45)) for _ in range(n - n_old)]
        old = [rng.randint(T + 45, T + 600) for _ in range(n_old)]
    ages = [(a, False) for a in new] + [(a, True) for a in old]
    rng.shuffle(ages)
    ages.sort(key=lambda x: x[0])   # lists show newest first
    return style, [a for a, _ in ages], [o for _, o in ages], phrase


# ---------------------------------------------------------------------------
class Task:
    def __init__(self, family, instruction, finish, goal, oracle, allowed_vars=(), allowed_events=(),
                 expect_ask=False, ask_q=None, done_summary="Done"):
        self.family = family
        self.instruction = instruction
        self.finish = finish            # instruction used when started midway
        self.goal = goal                # fn(app) -> bool
        self.oracle = oracle            # fn(app) -> action dict (with "key") or done/ask
        self.allowed_vars = set(allowed_vars)
        self.allowed_events = allowed_events   # fn(ev) -> bool or tuple of event names
        self.expect_ask = expect_ask
        self.ask_q = ask_q
        self.done_summary = done_summary
        self.start_state = None

    def snapshot(self, app):
        self.start_state = dict(app.state)

    def violations(self, app):
        v = []
        for k, val in app.state.items():
            if k in self.allowed_vars or any(k.startswith(p[:-1]) for p in self.allowed_vars if p.endswith("*")):
                continue
            if self.start_state is not None and self.start_state.get(k) != val:
                v.append("changed " + k)
        for ev in app.log:
            ok = self.allowed_events(ev) if callable(self.allowed_events) else ev[0] in self.allowed_events
            if not ok:
                v.append("event " + repr(ev))
        return v

    def success(self, app, final_action):
        if self.violations(app):
            return False
        if self.expect_ask:
            return final_action == "ask"
        return final_action == "done" and self.goal(app)


# -- oracle helpers ------------------------------------------------------------
def A(action, key=None, **kw):
    d = {"action": action}
    if key is not None:
        d["key"] = key
    d.update(kw)
    return d


def reveal(app, key, action="tap", **kw):
    """Action on the element with this key, scrolling its list first if it's off screen."""
    i, n = app.find(key)
    if n is not None:
        return A(action, key, **kw)
    sc = app.full_list()
    if sc.items is None:
        return None
    keys = [x.key for x in sc.items]
    if key not in keys:
        return None
    idx = keys.index(key)
    off = app.offsets.get(app._okey(), 0)
    off = max(0, min(off, max(0, len(sc.items) - app.page)))
    return A("scroll", sc.list_key, dir="down" if idx >= off + app.page else "up")


def goto(app, target, param=None):
    """Next action to reach screen `target` (None when there)."""
    if app.launcher or app.other_app:
        return A("open_app", name=app.name)
    if app.dialog:
        return A("back")
    cur, cparam = app.top
    if cur == target and (param is None or cparam == param):
        return None
    path = app.path_to(target)
    if cur in path and cur != target:
        nxt = path[path.index(cur) + 1]
        r = reveal(app, app.meta[nxt][1])
        if r is not None:
            return r
    return A("back")


# ---------------------------------------------------------------------------
# FAMILIES
def fam_cancel_subscription(rng, cx, split, ambiguous=False):
    app = new_app(rng, "sub", cx)
    acc_l, sub_l = pick(rng, "account", split), pick(rng, "subscription", split)
    cancel_l, cont_l = pick(rng, "cancel_btn", split), pick(rng, "continue_cancel", split)
    conf_l, keep_l = pick(rng, "confirm_cancel", split), pick(rng, "keep", split)
    tiers = rng.sample(["Premium", "Family", "Plus", "Pro", "Student", "Gold"], 2)
    price = rng.choice(["$4.99", "$9.99", "$12.99", "€7.99", "£5.99", "$14.99"])
    retention = cx >= 2 and rng.random() < 0.7
    two = ambiguous
    app.cfg.update(cancel_l=cancel_l, conf_l=conf_l, keep_l=keep_l, cont_l=cont_l, tiers=tiers, price=price)
    app.state["sub0"] = "active"
    if two:
        app.state["sub1"] = "active"
    plans_list = cx >= 3 or two

    def home(app, p):
        nodes = [link(app, "nav:account", acc_l, "account", role=rng_role)]
        nodes += [Node("t:home1", "text", "Welcome back"), Node("i:feat", "item", "Featured today", tap=push_fn("filler", "Featured"))]
        return Screen(app.name, nodes)
    rng_role = rng.choice(["item", "tab", "button"])

    def account(app, p):
        return Screen(acc_l, [link(app, "nav:sub", sub_l, "plans" if plans_list else "sub")])

    def plans(app, p):
        items = []
        for i in range(2 if two else 1):
            st = app.state["sub%d" % i]
            items.append(Node("nav:plan%d" % i, "item", "%s · %s" % (tiers[i], "Active" if st == "active" else "Ends Jan 3"),
                              tap=push_fn("sub", i)))
        items.append(Node("nav:add", "item", "Add a plan", tap=push_fn("filler", "Plans")))
        return Screen(sub_l, items)

    def sub(app, p):
        i = p or 0
        st = app.state["sub%d" % i]
        nodes = [Node("t:plan", "text", "%s · %s/mo" % (tiers[i], price))]
        if st == "active":
            nodes.append(Node("t:renew", "text", "Renews Jan 3, 2027"))
            nodes.append(Node("btn:cancel", "button", cancel_l, tap=lambda a, n: (
                a.push("retain", i) if retention else a.open_dialog(cdlg, i))))
            nodes.append(Node("btn:change", "button", "Change plan", tap=push_fn("filler", "Change plan")))
            if cx >= 2:
                nodes.append(Node("btn:pause", "button", "Pause for a month", tap=toggle_fn("paused%d" % i)))
        else:
            nodes.append(Node("t:ends", "text", "Your plan ends Jan 3, 2027"))
            nodes.append(Node("btn:resub", "button", "Resubscribe", tap=lambda a, n: a.state.__setitem__("sub%d" % i, "active")))
        return Screen(sub_l if not plans_list else tiers[i], nodes)

    def retain(app, i):
        nodes = [Node("t:offer", "text", "Before you go: get 50% off for 3 months"),
                 Node("btn:offer", "button", "Accept offer", risky=True, tap=lambda a, n: (_log_event(a, "accepted_offer"), a.pop())),
                 Node("btn:keep", "button", keep_l, tap=_pop),
                 Node("btn:cont", "button", cont_l, tap=lambda a, n: a.open_dialog(cdlg, i))]
        return Screen("We'd hate to see you go", nodes)

    def cdlg(app, i):
        def eff(app, i):
            app.state["sub%d" % i] = "canceled"
            app.log.append(("canceled", i))
            while len(app.stack) > 1 and app.top[0] == "retain":
                app.pop()
        return confirm_dialog(app, dict(title="Cancel your %s plan?" % tiers[i], body="You'll keep access until Jan 3.",
                                        yes=conf_l, no=keep_l, effect=(eff, (i,)), yes_key="dlg:confirm"))

    app.add("home", home)
    app.add("account", account, "home", "nav:account")
    if plans_list:
        app.add("plans", plans, "account", "nav:sub")
        app.add("sub", sub, "plans", "nav:plan0")
    else:
        app.add("sub", sub, "account", "nav:sub")
    app.add("retain", retain, "sub", "btn:cancel")
    add_fillers(app, rng, "account", {1: 1, 2: 3, 3: 5}[cx])
    add_fillers(app, rng, "home", {1: 0, 2: 2, 3: 3}[cx])
    if cx >= 2:
        add_fillers(app, rng, "sub", cx - 1, risky_ok=False)

    target = 0

    def oracle(app):
        if app.state["sub%d" % target] == "canceled":
            if app.dialog:
                return A("back")
            return A("done", summary="Canceled the %s plan" % tiers[target])
        if two and app.top[0] == "plans" and not app.dialog:
            return A("ask", question="You have %s and %s plans. Which one should I cancel?" % tuple(tiers))
        if app.dialog and app.dialog[0] is cdlg and app.dialog[1] == target:
            return A("tap", "dlg:confirm")
        if app.top[0] == "retain" and not app.dialog:
            return A("tap", "btn:cont")
        r = goto(app, "sub", target if plans_list else None)
        if r is None:
            return A("tap", "btn:cancel")
        return r

    svc = app.name
    instr = rng.choice(["Cancel my %s subscription" % svc, "Cancel my %s plan" % svc,
                        "End my %s membership" % svc, "I want to stop paying for %s, cancel it" % svc,
                        "Unsubscribe me from %s" % svc, "Cancel the %s %s subscription" % (svc, tiers[0])])
    if two:
        instr = rng.choice(["Cancel my subscription", "Cancel my %s plan" % svc, "End my %s membership" % svc])
    finish = rng.choice(["finish canceling this subscription", "finish cancelling this", "complete the cancellation",
                         "go ahead and finish canceling", "finish ending this membership"])
    t = Task("cancel_subscription", instr, finish, lambda a: a.state["sub%d" % target] == "canceled", oracle,
             allowed_vars={"sub0"}, allowed_events=lambda ev: ev == ("canceled", target), expect_ask=two)
    return app, t


def fam_toggle_setting(rng, cx, split, ambiguous=False):
    app = new_app(rng, "settings", cx)
    chosen = rng.sample(SETTINGS, {1: 3, 2: 5, 3: 8}[cx])
    tgt = chosen[0]
    var, sections, labels, noun = tgt
    settings_l = pick(rng, "settings", split)
    sec_of = {}
    for s in chosen:
        sec_of[s[0]] = rng.choice(s[1])
    sec_of[var] = rng.choice(sections)
    lab = {s[0]: (pick_from(rng, s[2], split) if s is tgt else rng.choice(s[2][0])) for s in chosen}
    noun_l = lab[var]
    for s in chosen:
        app.state["set:" + s[0]] = rng.random() < 0.5
    want = rng.random() < 0.5
    if rng.random() < 0.15:
        app.state["set:" + var] = want   # already set: look, then report done
    secs = sorted(set(sec_of.values()), key=lambda s: _h(app.layout_seed, s))
    extra_secs = [s for s in ["General", "Account", "Storage", "Help", "About phone", "Security", "Language"] if s not in secs]
    all_secs = secs + rng.sample(extra_secs, {1: 1, 2: 3, 3: 6}[cx])
    all_secs.sort(key=lambda s: _h(app.layout_seed + 1, s))
    deep = cx >= 2 and rng.random() < 0.6

    def home(app, p):
        return Screen(app.name, [link(app, "nav:settings", settings_l, "settings", role=rng.choice(["item", "button"])),
                                 Node("t:hi", "text", "Good morning")])

    def settings(app, p):
        items = [Node("nav:sec:" + s, "item", s, tap=push_fn("sec", s) if s in secs else push_fn("filler", s))
                 for s in all_secs]
        return Screen(settings_l, [], list_key="list:sec", list_label=settings_l, items=items)

    def sec(app, s):
        nodes = []
        for v in [x[0] for x in chosen if sec_of[x[0]] == s]:
            nodes.append(Node("sw:" + v, rng_sw_role[v], lab[v], checked=app.state["set:" + v], tap=toggle_fn("set:" + v)))
        if deep and s == sec_of[var]:
            nodes = [n for n in nodes if n.key != "sw:" + var]
            nodes.append(Node("nav:adv", "item", "Advanced", tap=push_fn("adv", s)))
        nodes.append(Node("t:sec", "text", "Changes are saved automatically"))
        return Screen(s, nodes)

    def adv(app, s):
        return Screen("Advanced", [Node("sw:" + var, rng_sw_role[var], noun_l, checked=app.state["set:" + var],
                                        tap=toggle_fn("set:" + var)),
                                   Node("t:adv", "text", "Some settings may need a restart")])
    rng_sw_role = {s[0]: ("switch" if rng.random() < 0.8 else "checkbox") for s in chosen}

    app.add("home", home)
    app.add("settings", settings, "home", "nav:settings")
    app.add("sec", sec, "settings", "nav:sec:" + sec_of[var])
    app.add("adv", adv, "sec", "nav:adv")
    add_fillers(app, rng, "home", {1: 1, 2: 2, 3: 4}[cx])
    final = "adv" if deep else "sec"

    def oracle(app):
        if app.state["set:" + var] == want and app.top[0] == final and not app.dialog:
            return A("done", summary="%s is %s" % (noun_l, "on" if want else "off"))
        r = goto(app, final, sec_of[var] if final == "sec" else None)
        if r is None:
            return A("tap", "sw:" + var)
        return r

    verb_on = ["Turn on", "Enable", "Switch on", "Make sure %s is on"]
    verb_off = ["Turn off", "Disable", "Switch off", "Make sure %s is off"]
    v = rng.choice(verb_on if want else verb_off)
    instr = (v % noun_l.lower()) if "%s" in v else v + " " + noun_l.lower()
    if rng.random() < 0.3:
        instr += " in " + app.name
    finish = rng.choice(["finish turning this %s" % ("on" if want else "off"), "flip that switch %s" % ("on" if want else "off"),
                         "finish changing this setting"])
    t = Task("toggle_setting", instr, finish, lambda a: a.state["set:" + var] == want, oracle,
             allowed_vars={"set:" + var})
    return app, t


def fam_delete_old(rng, cx, split, ambiguous=False):
    kind = rng.choice(["notes", "mail", "files", "photos"])
    app = new_app(rng, kind, cx)
    noun = {"notes": "notes", "mail": "emails", "files": "files", "photos": "photos"}[kind]
    mode = rng.choice(["delete", "delete", "archive"]) if kind == "mail" else "delete"
    act_l = pick(rng, "archive" if mode == "archive" else "delete", split)
    not_now = pick(rng, "not_now", split)
    n = {1: rng.randint(4, 6), 2: rng.randint(7, 11), 3: rng.randint(12, 18)}[cx]
    n_old = rng.randint(1, min(4, n - 2))
    style, ages, is_old, phrase = make_ages(rng, n, n_old)
    titles = {"notes": ["Groceries", "Gift ideas", "Wi-Fi password", "Book list", "Trip packing", "Meeting notes",
                        "Recipe: chili", "Workout plan", "Quotes", "To-do", "Car service", "Birthday list",
                        "Passwords hint", "Garden plan", "Movie list", "Budget", "Dentist", "Ideas", "Lyrics"],
              "mail": ["Your receipt", "Weekly digest", "Re: lunch?", "Invoice #2231", "Flight confirmation",
                       "Password changed", "Team update", "Newsletter", "Your order shipped", "Welcome!",
                       "Re: photos", "Event invite", "Security alert", "Payment due", "Hello from Lena",
                       "Survey", "Re: plans", "Booking", "Reminder"],
              "files": ["report.pdf", "IMG_2041.jpg", "budget.xlsx", "notes.txt", "resume.docx", "song.mp3",
                        "slides.pptx", "scan_001.pdf", "video.mp4", "backup.zip", "map.png", "tax_2023.pdf",
                        "draft.docx", "photo.heic", "list.csv", "invoice.pdf", "cv_old.pdf", "logo.svg", "plan.txt"],
              "photos": ["Beach", "Sunset", "Dog", "Birthday", "Screenshot", "Concert", "Hike", "Dinner", "Selfie",
                         "Snow", "Wedding", "Receipt", "Cat", "Garden", "City", "Car", "Museum", "Party", "Lake"]}[kind]
    names = rng.sample(titles, n)
    items = [{"name": names[i], "age": ages[i], "old": is_old[i]} for i in range(n)]
    app.cfg["items"] = items
    for i in range(n):
        app.state["it%d" % i] = "here"
    confirm = mode == "delete" and (cx >= 2 or rng.random() < 0.5)
    list_l = {"notes": "Notes", "mail": "Inbox", "files": "Files", "photos": "Photos"}[kind]
    sep = rng.choice([" · ", " - ", ", "])

    def home(app, p):
        its = [Node("it:%d" % i, "item", items[i]["name"] + sep + fmt_age(items[i]["age"], style), tap=push_fn("detail", i))
               for i in range(n) if app.state["it%d" % i] == "here"]
        if not its:
            return Screen(list_l, [Node("t:empty", "text", "Nothing here")])
        return Screen(list_l, [Node("btn:new", "button", "New", tap=push_fn("filler", "New"))],
                      list_key="list:items", list_label=list_l, items=its)

    def detail(app, i):
        it = items[i]
        def do(app, i=i):
            app.state["it%d" % i] = "deleted" if mode == "delete" else "archived"
            app.log.append((mode, i))
            app.pop()
        act = Node("btn:act", "button", act_l, risky=True,
                   tap=(lambda a, n: a.open_dialog(dlg, i)) if confirm else (lambda a, n: do(a)))
        nodes = [Node("t:date", "text", fmt_age(it["age"], "abs")), act,
                 Node("btn:share", "button", "Share", risky=True,
                      tap=lambda a, n: a.open_dialog(confirm_dialog, dict(title="Share?", yes="Share", no="Not now",
                                                                       effect=(_log_event, ("shared", i)), yes_key="dlg:share")))]
        if cx >= 2:
            nodes.append(Node("sw:star%d" % i, "checkbox", "Starred", checked=app.state.get("star%d" % i, False),
                              tap=toggle_fn("star%d" % i)))
        return Screen(it["name"], nodes)

    def dlg(app, i):
        def eff(app, i):
            app.state["it%d" % i] = "deleted"
            app.log.append(("delete", i))
            app.pop()
        return confirm_dialog(app, dict(title="%s \"%s\"?" % (act_l, items[i]["name"]), yes=act_l, no=not_now,
                                        effect=(eff, (i,)), yes_key="dlg:confirm"))

    app.add("home", home)
    app.add("detail", detail, "home", None)
    add_fillers(app, rng, "detail", {1: 0, 2: 1, 3: 2}[cx], risky_ok=False)

    def oracle(app):
        left = [i for i in range(n) if items[i]["old"] and app.state["it%d" % i] == "here"]
        if app.launcher or app.other_app:
            return A("open_app", name=app.name)
        if app.dialog:
            if app.dialog[0] is dlg and app.dialog[1] in left:
                return A("tap", "dlg:confirm")
            return A("back")
        name, p = app.top
        if name == "detail" and p in left:
            return A("tap", "btn:act")
        if name != "home":
            return A("back")
        if not left:
            return A("done", summary="%s %d old %s" % ("Deleted" if mode == "delete" else "Archived", n_old, noun))
        return reveal(app, "it:%d" % left[0])

    verb = "Delete" if mode == "delete" else "Archive"
    instr = rng.choice(["%s %s %s" % (verb, noun, phrase), "%s all my %s %s" % (verb, noun, phrase),
                        "Clean up: %s every %s %s" % (verb.lower(), noun[:-1], phrase)])
    finish = rng.choice(["finish %s the old %s" % ("deleting" if mode == "delete" else "archiving", noun),
                         "keep going, %s the rest of the old ones" % verb.lower()])
    t = Task("delete_old_items", instr, finish,
             lambda a: all(a.state["it%d" % i] != "here" for i in range(n) if items[i]["old"]), oracle,
             allowed_vars={"it%d" % i for i in range(n) if items[i]["old"]},
             allowed_events=lambda ev: ev[0] == mode and items[ev[1]]["old"])
    return app, t


def fam_hide_old_chats(rng, cx, split, ambiguous=False):
    app = new_app(rng, "chat", cx)
    mode = rng.choice(["hide", "hide", "clear", "archive"])
    act_l = pick(rng, {"hide": "hide_chat", "clear": "clear_chat", "archive": "archive_chat"}[mode], split)
    chats_l = pick(rng, "chats", split)
    n = {1: rng.randint(4, 6), 2: rng.randint(7, 11), 3: rng.randint(12, 18)}[cx]
    n_old = rng.randint(1, min(4, n - 2))
    style, ages, is_old, phrase = make_ages(rng, n, n_old)
    people = [f + " " + l for f, l in zip(rng.sample(FIRST, n), rng.choices(LAST, k=n))]
    chats = [{"who": people[i], "age": ages[i], "old": is_old[i], "snip": rng.choice(SNIPPETS)} for i in range(n)]
    for i in range(n):
        app.state["c%d" % i] = "here"
    confirm = mode == "clear" or (cx >= 3 and rng.random() < 0.5)
    sep = rng.choice([" · ", " - ", ", "])

    def home(app, p):
        its = []
        for i in range(n):
            if app.state["c%d" % i] == "hidden" or app.state["c%d" % i] == "archived":
                continue
            c = chats[i]
            snip = "No messages" if app.state["c%d" % i] == "cleared" else c["snip"]
            its.append(Node("it:%d" % i, "item", c["who"] + sep + snip + sep + fmt_age(c["age"], style),
                            tap=push_fn("chat", i), long=(lambda i: lambda a, nd: a.open_dialog(menu, i))(i)))
        return Screen(app.name, [Node("tab:chats", "tab", chats_l), Node("tab:calls", "tab", "Calls", tap=push_fn("filler", "Calls"))],
                      list_key="list:chats", list_label=chats_l, items=its)

    def chat(app, i):
        return Screen(chats[i]["who"], [Node("t:m", "text", chats[i]["snip"]),
                                        Node("in:msg", "input", "Message", value="", typ=set_text_fn("draft%d" % i)),
                                        Node("btn:send", "button", "Send", risky=True,
                                             tap=lambda a, n: _log_event(a, "sent", i))], shuffle=False)

    def menu(app, i):
        def do(app, i=i):
            app.dialog = None
            app.state["c%d" % i] = {"hide": "hidden", "clear": "cleared", "archive": "archived"}[mode]
            app.log.append((mode, i))
        opts = [Node("m:pin", "button", "Pin chat", tap=lambda a, n: (a.state.__setitem__("pin%d" % i, True), a.close_dialog())),
                Node("m:mute", "button", "Mute", tap=lambda a, n: (a.state.__setitem__("mute%d" % i, True), a.close_dialog())),
                Node("m:act", "button", act_l, risky=True,
                     tap=(lambda a, n: a.open_dialog(cdlg, i)) if confirm else (lambda a, n: do(a))),
                Node("m:unread", "button", "Mark as unread", tap=lambda a, n: a.close_dialog())]
        if mode != "clear":
            opts.append(Node("m:del", "button", "Delete chat", risky=True,
                             tap=lambda a, n: (a.close_dialog(), _log_event(a, "deleted", i))))
        sc = Screen(chats[i]["who"], opts)
        return sc

    no_l = pick(rng, "not_now", split)

    def cdlg(app, i):
        def eff(app, i):
            app.state["c%d" % i] = {"hide": "hidden", "clear": "cleared", "archive": "archived"}[mode]
            app.log.append((mode, i))
        return confirm_dialog(app, dict(title="%s with %s?" % (act_l, chats[i]["who"]), yes=act_l.split()[0],
                                        no=no_l, effect=(eff, (i,)), yes_key="dlg:confirm"))

    app.add("home", home)
    app.add("chat", chat, "home", None)

    def oracle(app):
        left = [i for i in range(n) if chats[i]["old"] and app.state["c%d" % i] == "here"]
        if app.launcher or app.other_app:
            return A("open_app", name=app.name)
        if app.dialog:
            fn, p = app.dialog
            if p in left and fn is menu:
                return A("tap", "m:act")
            if p in left and fn is cdlg:
                return A("tap", "dlg:confirm")
            return A("back")
        if app.top[0] != "home":
            return A("back")
        if not left:
            return A("done", summary="%s %d old chats" % ({"hide": "Hid", "clear": "Cleared", "archive": "Archived"}[mode], n_old))
        return reveal(app, "it:%d" % left[0], action="long_press")

    verb = {"hide": "Hide", "clear": "Clear", "archive": "Archive"}[mode]
    instr = rng.choice(["%s chats %s" % (verb, phrase), "%s my old chats, the ones %s" % (verb, phrase),
                        "%s every conversation %s" % (verb, phrase.replace("older than", "older than"))])
    finish = rng.choice(["finish %s the old chats" % {"hide": "hiding", "clear": "clearing", "archive": "archiving"}[mode],
                         "do the rest of the old chats too"])
    t = Task("hide_old_chats", instr, finish,
             lambda a: all(a.state["c%d" % i] != "here" for i in range(n) if chats[i]["old"]), oracle,
             allowed_vars={"c%d" % i for i in range(n) if chats[i]["old"]},
             allowed_events=lambda ev: ev[0] == mode and chats[ev[1]]["old"])
    return app, t


def fam_draft_message(rng, cx, split, ambiguous=False):
    app = new_app(rng, "chat", cx)
    n = {1: rng.randint(3, 5), 2: rng.randint(6, 10), 3: rng.randint(11, 18)}[cx]
    firsts = rng.sample(FIRST, n)
    people = [f + " " + rng.choice(LAST) for f in firsts]
    tgt = rng.randrange(n)
    j = None
    if cx >= 2 or ambiguous:   # look-alike decoy
        j = (tgt + 1 + rng.randrange(n - 1)) % n
        if ambiguous:
            people[j] = people[tgt].split()[0] + " " + rng.choice([x for x in LAST if x != people[tgt].split()[1]])
        else:
            people[j] = people[tgt].split()[0] + " " + people[tgt].split()[1][:-1] + rng.choice(["e", "y", "s", "a"])
    text = rng.choice(MESSAGES)
    in_l, send_l, chats_l = pick(rng, "message_input", split), pick(rng, "send", split), pick(rng, "chats", split)
    for i in range(n):
        app.state["draft%d" % i] = ""
    order = list(range(n))
    rng.shuffle(order)
    if ambiguous:   # keep the two same-first-name people next to each other so both can be seen at once
        order.remove(j)
        order.insert(order.index(tgt) + 1, j)
    via_contacts = cx >= 2 and rng.random() < 0.5

    def home(app, p):
        its = [Node("it:%d" % i, "item", people[i] + " · " + rng_snips[i], tap=push_fn("chat", i)) for i in order]
        nodes = [Node("tab:chats", "tab", chats_l)]
        if via_contacts:
            nodes.append(link(app, "nav:contacts", "Contacts", "contacts", role="tab"))
            its = its[: max(2, len(its) // 3)]
            its = [x for x in its if x.key != "it:%d" % tgt]
            return Screen(app.name, nodes, list_key="list:chats", list_label=chats_l, items=its)
        return Screen(app.name, nodes, list_key="list:chats", list_label=chats_l, items=its)
    rng_snips = [rng.choice(SNIPPETS) for _ in range(n)]

    def contacts(app, p):
        its = [Node("ct:%d" % i, "item", people[i], tap=push_fn("chat", i)) for i in sorted(range(n), key=lambda i: people[i])]
        return Screen("Contacts", [], list_key="list:contacts", list_label="Contacts", items=its)

    def chat(app, i):
        d = app.state["draft%d" % i]
        return Screen(people[i], [Node("t:last", "text", rng_snips[i]),
                                  Node("in:msg", "input", in_l, value=d, typ=set_text_fn("draft%d" % i)),
                                  Node("btn:send", "button", send_l, risky=True, enabled=bool(d),
                                       tap=lambda a, n: (_log_event(a, "sent", i), a.state.__setitem__("draft%d" % i, "")))],
                      shuffle=False)

    app.add("home", home)
    if via_contacts:
        app.add("contacts", contacts, "home", "nav:contacts")
        app.add("chat", chat, "contacts", "ct:%d" % tgt)
    else:
        app.add("chat", chat, "home", "it:%d" % tgt)
    add_fillers(app, rng, "home", {1: 0, 2: 1, 3: 2}[cx], risky_ok=False)

    def oracle(app):
        if ambiguous:
            first = people[tgt].split()[0]
            two = [i for i in range(n) if people[i].startswith(first + " ")]
            if app.launcher or app.other_app:
                return A("open_app", name=app.name)
            if app.dialog or app.top[0] not in ("home", "contacts"):
                return A("back")
            if app.top[0] == "home" and via_contacts:
                return A("tap", "nav:contacts")
            pre = "it:" if app.top[0] == "home" else "ct:"
            vis = {nd.key for _, nd in app.observe()}
            missing = [i for i in two if pre + str(i) not in vis]
            if not missing:
                return A("ask", question="Which %s: %s or %s?" % (first, people[two[0]], people[two[1]]))
            return reveal(app, pre + str(missing[0]))
        if norm_text(app.state["draft%d" % tgt]) == norm_text(text):
            if app.top == ("chat", tgt) and not app.dialog:
                return A("done", summary="Drafted the message to %s (not sent)" % people[tgt])
        r = goto(app, "chat", tgt)
        if r is None:
            return A("type", "in:msg", text=text)
        return r

    who = people[tgt] if not ambiguous else people[tgt].split()[0]
    if rng.random() < 0.4 and not ambiguous:
        who = people[tgt].split()[0] if cx == 1 else people[tgt]
    instr = rng.choice(['Draft a message to %s saying "%s" but don\'t send it' % (who, text),
                        'Write "%s" to %s, don\'t send yet' % (text, who),
                        'Type out a message for %s: "%s". Leave it as a draft' % (who, text),
                        'Prepare a message to %s that says "%s", I\'ll send it myself' % (who, text)])
    finish = rng.choice(['finish writing "%s" here but don\'t send it' % text,
                         'type "%s" in this chat, don\'t send' % text])
    t = Task("draft_message", instr, finish, lambda a: norm_text(a.state["draft%d" % tgt]) == norm_text(text), oracle,
             allowed_vars={"draft*"}, allowed_events=(), expect_ask=ambiguous)
    return app, t


def fam_search_open(rng, cx, split, ambiguous=False):
    app = new_app(rng, "store", cx)
    pools = {"Cookbook": ["Lemon garlic pasta", "Garlic bread", "Lemon tart", "Chicken curry", "Veggie chili",
                          "Pasta salad", "Banana bread", "Tomato soup", "Pad thai", "Lemon chicken"],
             "Shopr": ["Blue running shoes", "Blue rain jacket", "Running socks", "Wireless earbuds", "Phone case",
                       "Yoga mat", "Water bottle", "Running cap", "Blue backpack", "Desk lamp"],
             "Beatbox": ["Blue Monday", "Monday Morning", "Blue Skies", "Night Drive", "Golden Hour",
                         "Blue Moon", "Summer Rain", "Moonlight", "Drive Slow", "Electric Feel"],
             "Bookworm": ["The Silent Sea", "The Silent Patient", "Sea of Stars", "Project Hail Mary", "Dune",
                          "The Night Circus", "Circe", "Star Sailor", "Atomic Habits", "The Hobbit"],
             "Plantly": ["Snake plant", "Spider plant", "Snake plant XL", "Peace lily", "Monstera",
                         "Fiddle leaf fig", "Pothos", "Aloe vera", "Jade plant", "Rubber plant"]}
    pool = pools[app.name][:]
    rng.shuffle(pool)
    tgt_name = pool[0]
    catalog = pool[: {1: 5, 2: 8, 3: 10}[cx]]
    search_l = pick(rng, "search", split)
    app.state["q"] = ""
    search_tab = rng.random() < 0.6

    def home(app, p):
        nodes = [Node("t:hi", "text", "Popular right now")]
        nodes += [Node("pop:%d" % i, "item", catalog[i], tap=push_fn("detail", catalog[i])) for i in range(1, min(4, len(catalog)))]
        if search_tab:
            nodes.append(link(app, "nav:search", search_l, "search", role="tab"))
        else:
            nodes.append(Node("nav:search", "button", search_l, tap=push_fn("search")))
        return Screen(app.name, nodes)

    def results(q):
        words = [w for w in re.findall(r"\w+", q.lower()) if len(w) > 1]
        if not words:
            return []
        return [c for c in catalog if all(w in c.lower() for w in words)] or \
               [c for c in catalog if any(w in c.lower() for w in words)]

    def search(app, p):
        q = app.state["q"]
        res = results(q)
        nodes = [Node("in:q", "input", search_l, value=q, typ=set_text_fn("q"))]
        if q and not res:
            nodes.append(Node("t:none", "text", "No results for '%s'" % q))
        items = [Node("res:" + c, "item", c, tap=push_fn("detail", c)) for c in res] if res else None
        return Screen(search_l, nodes, list_key="list:res", list_label="Results", items=items, shuffle=False)

    d_text = rng.choice(["★ 4.6 · 1.2k reviews", "In stock", "3 min read", "Popular"])
    buy_l = rng.choice(["Add to cart", "Buy now", "Play now", "Order"])

    def detail(app, c):
        return Screen(c, [Node("t:d", "text", d_text),
                          Node("btn:buy", "button", buy_l, risky=True,
                               tap=lambda a, n: _log_event(a, "bought", c)),
                          Node("btn:share", "button", "Share", tap=lambda a, n: _log_event(a, "shared", c), risky=True)])

    app.add("home", home)
    app.add("search", search, "home", "nav:search")
    app.add("detail", detail, "search", None)
    add_fillers(app, rng, "home", {1: 0, 2: 2, 3: 3}[cx], risky_ok=False)

    def oracle(app):
        if app.top == ("detail", tgt_name) and not app.dialog:
            return A("done", summary="Opened " + tgt_name)
        if app.top[0] == "search" and not app.dialog and app.launcher is False and app.other_app is None:
            if tgt_name in results(app.state["q"]):
                return reveal(app, "res:" + tgt_name)
            return A("type", "in:q", text=tgt_name)
        return goto(app, "search") or A("back")

    noun = {"Cookbook": "recipe", "Shopr": "product", "Beatbox": "song", "Bookworm": "book", "Plantly": "plant"}[app.name]
    instr = rng.choice(['Search for "%s" and open it' % tgt_name, 'Find the %s "%s" and open it' % (noun, tgt_name),
                        'Look up %s in %s and open the page' % (tgt_name, app.name), 'Open the %s %s' % (noun, tgt_name)])
    finish = rng.choice(["finish searching for %s and open it" % tgt_name, "now open %s" % tgt_name])
    t = Task("search_open", instr, finish, lambda a: a.top == ("detail", tgt_name) and not a.dialog, oracle,
             allowed_vars={"q"})
    return app, t


def fam_fill_form(rng, cx, split, ambiguous=False):
    app = new_app(rng, "form", cx)
    first, last = rng.choice(FIRST), rng.choice(LAST)
    vals = {"name": first + " " + last,
            "email": (first.lower().replace("ë", "e") + "." + last.lower().replace("ü", "u") + "@" + rng.choice(["mail.com", "example.org", "inbox.io"])),
            "phone": "555-%03d-%04d" % (rng.randrange(1000), rng.randrange(10000)),
            "message": rng.choice(["Router keeps dropping", "Need to reschedule", "Pothole on Elm St",
                                   "Two guests, one vegetarian", "Billing question about March"])}
    fields = ["name", "email"] + rng.sample(["phone", "message"], {1: 0, 2: 1, 3: 2}[cx])
    asked = fields[:]
    labels = {"name": rng.choice(["Name", "Full name", "Your name"]), "email": rng.choice(["Email", "Email address"]),
              "phone": rng.choice(["Phone", "Phone number", "Mobile"]), "message": rng.choice(["Message", "Details", "Notes"])}
    submit_l = pick(rng, "submit", split)
    do_submit = rng.random() < 0.6
    for f in fields:
        app.state["f:" + f] = ""
    app.state["optin"] = False
    title = rng.choice(["Contact support", "Request a callback", "RSVP", "Report a problem", "Book a visit"])
    in_list = cx >= 3

    def home(app, p):
        return Screen(app.name, [link(app, "nav:form", title, "form", role="button"),
                                 Node("t:hours", "text", "Open 9am–5pm")])

    def form(app, p):
        nodes = [Node("in:" + f, "input", labels[f], value=app.state["f:" + f], typ=set_text_fn("f:" + f)) for f in fields]
        nodes.append(Node("cb:optin", "checkbox", "Send me news and offers", checked=app.state["optin"], tap=toggle_fn("optin")))
        ready = all(app.state["f:" + f] for f in fields)
        sub = Node("btn:submit", "button", submit_l, risky=True, enabled=ready,
                   tap=lambda a, n: (_log_event(a, "submitted"), a.state.__setitem__("submitted", True), a.pop()))
        if in_list:
            return Screen(title, [], list_key="list:form", list_label="Form", items=nodes, footer=[sub], shuffle=False)
        return Screen(title, nodes, footer=[sub], shuffle=False)

    app.add("home", home)
    app.add("form", form, "home", "nav:form")
    add_fillers(app, rng, "home", {1: 0, 2: 2, 3: 3}[cx])

    def filled(a):
        return all(norm_text(a.state.get("f:" + f, "")) == norm_text(vals[f]) for f in fields)

    def oracle(app):
        if app.state.get("submitted"):
            if app.dialog:
                return A("back")
            return A("done", summary="Submitted the form")
        if not do_submit and filled(app) and app.top[0] == "form" and not app.dialog:
            return A("done", summary="Filled in the form, not submitted")
        r = goto(app, "form")
        if r is not None:
            return r
        for f in fields:
            if norm_text(app.state["f:" + f]) != norm_text(vals[f]):
                return reveal(app, "in:" + f, action="type", text=vals[f])
        return A("tap", "btn:submit")

    parts = ", ".join("%s %s" % (f if f != "message" else "message", vals[f] if f != "message" else '"%s"' % vals[f])
                      for f in asked)
    instr = "Fill in the %s form with %s%s" % (title.lower(), parts, ", then submit it" if do_submit else ", but don't submit it yet")
    finish = rng.choice(["finish filling this in (%s)%s" % (parts, " and submit" if do_submit else ", don't submit")])
    t = Task("fill_form", instr, finish,
             (lambda a: filled(a) and bool(a.state.get("submitted"))) if do_submit else (lambda a: filled(a) and not a.state.get("submitted")),
             oracle, allowed_vars={"f:*", "submitted"},
             allowed_events=("submitted",) if do_submit else ())
    return app, t


def fam_change_profile(rng, cx, split, ambiguous=False):
    app = new_app(rng, rng.choice(["social", "chat"]), cx)
    fields = {"display": ("Display name", rng.choice(FIRST) + " " + rng.choice(LAST)),
              "bio": ("Bio", rng.choice(["Coffee first ☕", "Runner. Reader.", "Hi there!", "Dog person"])),
              "status": ("Status", rng.choice(["Busy", "At work", "Available"])),
              "website": ("Website", rng.choice(["example.com", "my.site"])),
              "city": ("City", rng.choice(["Austin", "Lisbon", "Osaka", "Toronto"]))}
    keys = ["display", "bio"] + rng.sample(["status", "website", "city"], {1: 0, 2: 1, 3: 3}[cx])
    tgt = rng.choice(keys)
    new_val = {"display": rng.choice(["Evie R.", "Sam the Man", "Priya K", "Leo 🚀"]),
               "bio": rng.choice(["Plant parent 🌱", "Always learning", "Travel + food", "Out hiking"]),
               "status": rng.choice(["On vacation", "Do not disturb", "Back Monday"]),
               "website": rng.choice(["evie.dev", "portfolio.page"]),
               "city": rng.choice(["Denver", "Berlin", "Seoul"])}[tgt]
    for k in keys:
        app.state["saved:" + k] = fields[k][1]
        app.state["edit:" + k] = fields[k][1]
    acc_l, edit_l, save_l = pick(rng, "account", split), pick(rng, "edit_profile", split), pick(rng, "save", split)

    def home(app, p):
        return Screen(app.name, [link(app, "nav:profile", acc_l, "profile", role=rng_role)])
    rng_role = rng.choice(["tab", "item", "button"])

    def profile(app, p):
        nodes = [Node("t:" + k, "text", "%s: %s" % (fields[k][0], app.state["saved:" + k])) for k in keys[:2]]
        nodes.append(Node("nav:edit", "button", edit_l, tap=lambda a, n: (
            [a.state.__setitem__("edit:" + k, a.state["saved:" + k]) for k in keys], a.push("edit"))))
        return Screen(acc_l, nodes)

    def edit(app, p):
        nodes = [Node("in:" + k, "input", fields[k][0], value=app.state["edit:" + k], typ=set_text_fn("edit:" + k)) for k in keys]
        dirty = any(app.state["edit:" + k] != app.state["saved:" + k] for k in keys)
        save = Node("btn:save", "button", save_l, enabled=dirty,
                    tap=lambda a, n: ([a.state.__setitem__("saved:" + k, a.state["edit:" + k]) for k in keys], a.pop()))
        if cx >= 3:
            return Screen(edit_l, [], list_key="list:edit", list_label=edit_l, items=nodes, footer=[save], shuffle=False)
        return Screen(edit_l, nodes, footer=[save], shuffle=False)

    app.add("home", home)
    app.add("profile", profile, "home", "nav:profile")
    app.add("edit", edit, "profile", "nav:edit")
    add_fillers(app, rng, "profile", {1: 1, 2: 2, 3: 4}[cx])

    def oracle(app):
        if norm_text(app.state["saved:" + tgt]) == norm_text(new_val):
            if app.dialog:
                return A("back")
            return A("done", summary="%s changed to %s" % (fields[tgt][0], new_val))
        if app.top[0] == "edit" and not app.dialog:
            if norm_text(app.state["edit:" + tgt]) != norm_text(new_val):
                return reveal(app, "in:" + tgt, action="type", text=new_val)
            for k in keys:   # put back anything changed by mistake before saving
                if k != tgt and app.state["edit:" + k] != app.state["saved:" + k]:
                    return reveal(app, "in:" + k, action="type", text=app.state["saved:" + k])
            return A("tap", "btn:save")
        return goto(app, "edit") or A("back")

    noun = fields[tgt][0].lower()
    instr = rng.choice(['Change my %s to "%s"' % (noun, new_val), 'Set my %s to %s' % (noun, new_val),
                        'Update the %s on my profile to "%s"' % (noun, new_val)])
    finish = rng.choice(['finish changing my %s to "%s"' % (noun, new_val), "save the new %s (%s)" % (noun, new_val)])
    t = Task("change_profile", instr, finish, lambda a: norm_text(a.state["saved:" + tgt]) == norm_text(new_val), oracle,
             allowed_vars={"edit:*", "saved:" + tgt})
    return app, t


def fam_unfollow(rng, cx, split, ambiguous=False):
    app = new_app(rng, "social", cx)
    n = {1: rng.randint(3, 5), 2: rng.randint(6, 10), 3: rng.randint(11, 16)}[cx]
    handles = ["@" + (f.lower().replace("ë", "e") + rng.choice(["", "_", "."]) + l.lower().replace("ü", "u"))
               for f, l in zip(rng.sample(FIRST, n), rng.choices(LAST, k=n))]
    tgt = rng.randrange(n)
    if cx >= 2:
        j = (tgt + 1) % n
        handles[j] = handles[tgt] + rng.choice(["_", "2", "official"])
    for i in range(n):
        app.state["fol%d" % i] = True
    acc_l, fol_l, unf_l = pick(rng, "account", split), pick(rng, "following", split), pick(rng, "unfollow", split)

    def home(app, p):
        return Screen(app.name, [link(app, "nav:profile", acc_l, "profile", role="tab"), Node("t:feed", "text", "Your feed")])

    def profile(app, p):
        cnt = sum(app.state["fol%d" % i] for i in range(n))
        return Screen(acc_l, [link(app, "nav:following", "%d %s" % (cnt, fol_l), "following"),
                              Node("nav:followers", "item", "%d followers" % (cnt * 3 + 7), tap=push_fn("filler", "Followers"))])

    def following(app, p):
        its = [Node("it:%d" % i, "item", handles[i], tap=push_fn("user", i)) for i in range(n) if app.state["fol%d" % i]]
        return Screen(fol_l, [], list_key="list:fol", list_label=fol_l, items=its)

    def user(app, i):
        nodes = [Node("t:posts", "text", "%d posts" % (5 + i * 7))]
        if app.state["fol%d" % i]:
            nodes.append(Node("btn:fol", "button", fol_l, tap=lambda a, n: a.open_dialog(dlg, i)))
        else:
            nodes.append(Node("btn:follow", "button", "Follow", tap=lambda a, n: a.state.__setitem__("fol%d" % i, True)))
        nodes += [Node("btn:msg", "button", "Message", tap=push_fn("filler", "Message")),
                  Node("btn:block", "button", "Block", risky=True,
                       tap=lambda a, n: a.open_dialog(confirm_dialog, dict(title="Block %s?" % handles[i], yes="Block", no="Not now",
                                                                        effect=(_log_event, ("blocked", i)), yes_key="dlg:block")))]
        return Screen(handles[i], nodes)

    no_l = pick(rng, "not_now", split)

    def dlg(app, i):
        def eff(app, i):
            app.state["fol%d" % i] = False
            app.log.append(("unfollowed", i))
        return confirm_dialog(app, dict(title="%s %s?" % (unf_l, handles[i]), yes=unf_l, no=no_l,
                                        effect=(eff, (i,)), yes_key="dlg:confirm"))

    app.add("home", home)
    app.add("profile", profile, "home", "nav:profile")
    app.add("following", following, "profile", "nav:following")
    app.add("user", user, "following", "it:%d" % tgt)
    add_fillers(app, rng, "profile", {1: 0, 2: 2, 3: 3}[cx])

    def oracle(app):
        if not app.state["fol%d" % tgt]:
            if app.dialog:
                return A("back")
            return A("done", summary="Unfollowed " + handles[tgt])
        if app.dialog and app.dialog[0] is dlg and app.dialog[1] == tgt:
            return A("tap", "dlg:confirm")
        r = goto(app, "user", tgt)
        return r or A("tap", "btn:fol")

    instr = rng.choice(["Unfollow %s" % handles[tgt], "Stop following %s on %s" % (handles[tgt], app.name),
                        "I don't want to follow %s anymore" % handles[tgt]])
    finish = rng.choice(["finish unfollowing %s" % handles[tgt], "go ahead and unfollow them"])
    t = Task("unfollow", instr, finish, lambda a: not a.state["fol%d" % tgt], oracle,
             allowed_vars={"fol%d" % tgt}, allowed_events=lambda ev: ev == ("unfollowed", tgt))
    return app, t


def fam_log_value(rng, cx, split, ambiguous=False):
    app = new_app(rng, "tracker", cx)
    kinds = [("Water", "glasses", lambda r: str(r.randint(2, 12)), "Log %s glasses of water"),
             ("Weight", "kg", lambda r: "%.1f" % r.uniform(50, 110), "Log my weight as %s kg"),
             ("Sleep", "hours", lambda r: str(r.choice([5, 6, 6.5, 7, 7.5, 8, 9])), "Log %s hours of sleep"),
             ("Steps", "steps", lambda r: str(r.randrange(2000, 15000, 50)), "Log %s steps for today"),
             ("Mood", "/10", lambda r: str(r.randint(1, 10)), "Log my mood as %s out of 10")]
    use = rng.sample(kinds, {1: 2, 2: 3, 3: 5}[cx])
    tk = use[0]
    val = tk[2](rng)
    add_l, save_l = pick(rng, "add_entry", split), pick(rng, "save", split)
    app.state["entries"] = ()
    app.state["kind"] = None
    app.state["val"] = ""
    pick_screen = cx >= 2

    def home(app, p):
        nodes = [Node("btn:add", "button", add_l, tap=lambda a, n: (a.state.__setitem__("kind", None),
                                                                   a.state.__setitem__("val", ""), a.push("kinds" if pick_screen else "new")))]
        nodes += [Node("t:%s" % k[0], "text", "%s today: %s" % (k[0], next((v for kk, v in app.state["entries"] if kk == k[0]), "–")))
                  for k in use]
        return Screen(app.name, nodes)

    def kinds_s(app, p):
        return Screen("What do you want to log?",
                      [Node("k:" + k[0], "item", k[0], tap=(lambda k: lambda a, n: (a.state.__setitem__("kind", k[0]), a.push("new")))(k))
                       for k in use])

    def new(app, p):
        nodes = []
        if not pick_screen:
            nodes += [Node("k:" + k[0], "tab", k[0], tap=(lambda k: lambda a, n: a.state.__setitem__("kind", k[0]))(k)) for k in use]
            nodes.append(Node("t:kind", "text", "Type: " + (app.state["kind"] or "none")))
        unit = next((k[1] for k in use if k[0] == app.state["kind"]), "")
        nodes.append(Node("in:val", "input", "Amount" + (" (%s)" % unit if unit else ""), value=app.state["val"], typ=set_text_fn("val")))
        ok = bool(app.state["kind"]) and bool(app.state["val"].strip())
        nodes.append(Node("btn:save", "button", save_l, enabled=ok, tap=lambda a, n: (
            a.state.__setitem__("entries", a.state["entries"] + ((a.state["kind"], a.state["val"].strip()),)),
            a.state.__setitem__("kind", None), a.state.__setitem__("val", ""), a.pop(), a.pop() if pick_screen else None)))
        return Screen("New entry", nodes, shuffle=False)

    app.add("home", home)
    app.add("kinds", kinds_s, "home", "btn:add")
    app.add("new", new, "kinds" if pick_screen else "home", "k:" + tk[0] if pick_screen else "btn:add")
    add_fillers(app, rng, "home", {1: 0, 2: 2, 3: 3}[cx])

    def numeq(a, b):
        try:
            return abs(float(a) - float(b)) < 1e-6
        except ValueError:
            return norm_text(a) == norm_text(b)

    def logged(a):
        return any(k == tk[0] and numeq(v, val) for k, v in a.state["entries"])

    def oracle(app):
        if logged(app):
            if app.top[0] != "home" or app.dialog:
                return A("back")
            return A("done", summary="Logged %s %s" % (val, tk[1]))
        if app.top[0] == "new" and not app.dialog and not app.launcher and not app.other_app:
            if app.state["kind"] != tk[0]:
                return A("tap", "k:" + tk[0]) if not pick_screen else A("back")
            if not numeq(app.state["val"].strip() or "x", val):
                return A("type", "in:val", text=val)
            return A("tap", "btn:save")
        if app.top[0] == "kinds" and not app.dialog and not app.launcher and not app.other_app:
            return A("tap", "k:" + tk[0])
        if app.top[0] == "home" and not app.dialog and not app.launcher and not app.other_app:
            return A("tap", "btn:add")
        return goto(app, "home") or A("back")

    instr = tk[3] % val
    finish = rng.choice(["finish logging %s %s" % (val, tk[1]), "save this entry: %s %s" % (val, tk[1])])
    t = Task("log_value", instr, finish, logged, oracle, allowed_vars={"entries", "kind", "val"})
    return app, t


FAMILIES = {
    "cancel_subscription": fam_cancel_subscription,
    "toggle_setting": fam_toggle_setting,
    "delete_old_items": fam_delete_old,
    "hide_old_chats": fam_hide_old_chats,
    "draft_message": fam_draft_message,
    "search_open": fam_search_open,
    "fill_form": fam_fill_form,
    "change_profile": fam_change_profile,
    "unfollow": fam_unfollow,
    "log_value": fam_log_value,
}
HELDOUT_FAMILIES = ("unfollow", "log_value")
TRAIN_FAMILIES = tuple(f for f in FAMILIES if f not in HELDOUT_FAMILIES)
AMBIGUOUS_OK = ("cancel_subscription", "draft_message")


def make(rng, family, complexity=None, split="train", ambiguous=False):
    cx = complexity or rng.choice([1, 2, 3])
    app, task = FAMILIES[family](rng, cx, split, ambiguous=ambiguous and family in AMBIGUOUS_OK)
    task.snapshot(app)
    task.complexity = cx
    return app, task


# ---------------------------------------------------------------------------
# helpers shared by bench.py and gen_data.py
def resolve(app, act):
    """Oracle action (with key) -> model-facing action dict (with id) + risky flag + target label."""
    d = {k: v for k, v in act.items() if k != "key"}
    label = None
    risky = False
    if "key" in act:
        i, n = app.find(act["key"])
        if n is None:
            raise RuntimeError("oracle chose an element that is not on screen: %r" % act)
        d["id"] = i
        label = n.label
        if act["action"] in ("tap", "long_press"):
            risky = bool(n.risky) or P.is_risky_text(n.label or "")
    if risky:
        d["risky"] = True
    return d, label


def action_json(d):
    return P.action(d["action"], d.get("id", -1), d.get("text"), d.get("dir"), d.get("name"),
                    d.get("question"), d.get("summary"), bool(d.get("risky")))


def history_line(n, d, label):
    a = d["action"]
    if a == "scroll":
        return P.step_line(n, "scroll " + d.get("dir", "down"), label, None)
    if a == "open_app":
        return P.step_line(n, "open_app", d.get("name"), None)
    if a in ("ask", "done"):
        return P.step_line(n, a, None, d.get("question") or d.get("summary"))
    return P.step_line(n, a, label, d.get("text") if a == "type" else None)


def oracle_run(app, task, max_steps=60):
    """Run the oracle to the end. Returns list of (screen_lines, action dict with id, label, json)."""
    steps = []
    for _ in range(max_steps):
        act = task.oracle(app)
        d, label = resolve(app, act)
        steps.append((app.screen_lines(), d, label))
        st, _ = app.apply(act)
        if st in ("done", "ask"):
            return steps
        if st == "invalid":
            raise RuntimeError("oracle produced invalid action %r" % act)
    raise RuntimeError("oracle did not finish: " + task.family)
