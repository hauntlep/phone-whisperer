"""Byte-for-byte mirror of app/src/main/java/com/phonewhisperer/Prompt.java.

The model trained in Colab must see exactly the text the phone sends, so every
string here is built the same way the Java code builds it. Change both together.
fixtures/format_cases.json holds inputs + expected outputs so the Java side can
be checked against this file.

Java quirks mirrored on purpose:
  * String.length()/substring() count UTF-16 code units, not code points.
  * String.trim() strips every char <= U+0020 (not Unicode whitespace).
  * replaceAll("\\s+", " "): Java's \\s is ASCII only: [ \\t\\n\\x0B\\f\\r].
  * RISKY_WORDS is used with String.matches() = full match.
"""
import re

SYSTEM = (
    "You are Phone Whisperer, an assistant that operates an Android phone for its owner.\n"
    "Each turn you get the owner's task, the steps done so far and the elements on the screen.\n"
    "Reply with exactly one JSON object for the next action, and nothing else.\n"
    "Actions:\n"
    "{\"action\":\"tap\",\"id\":N}\n"
    "{\"action\":\"long_press\",\"id\":N}\n"
    "{\"action\":\"type\",\"id\":N,\"text\":\"...\"}\n"
    "{\"action\":\"scroll\",\"id\":N,\"dir\":\"down\"} (dir is up or down)\n"
    "{\"action\":\"back\"}\n"
    "{\"action\":\"home\"}\n"
    "{\"action\":\"open_app\",\"name\":\"...\"}\n"
    "{\"action\":\"wait\"}\n"
    "{\"action\":\"ask\",\"question\":\"...\"} when the task is unclear or you need the owner\n"
    "{\"action\":\"done\",\"summary\":\"...\"} when the task is finished\n"
    "Add \"risky\":true to any action that sends, posts, shares, deletes, cancels, pays, buys or cannot be undone.\n"
    "Only use ids that appear on the screen. If an example from the owner is given, follow the same steps."
)

RISKY_WORDS = (
    "(?i).*\\b(send|post|share|publish|delete|remove|erase|clear|cancel|unsubscribe|end|terminate|hide|archive|block|report|"
    "unfriend|unfollow|leave|pay|buy|purchase|order|checkout|subscribe|confirm|transfer|reset|sign out|log out|uninstall)\\b.*"
)
_RISKY_RE = re.compile(RISKY_WORDS)

ROLES = ("button", "text", "input", "switch", "checkbox", "list", "image", "item", "tab")
ACTIONS = ("tap", "long_press", "type", "scroll", "back", "home", "open_app", "wait", "ask", "done")

# Chat template the phone uses (same text Qwen2.5's template makes when a system message is given).
IM_START, IM_END, ENDOFTEXT = "<|im_start|>", "<|im_end|>", "<|endoftext|>"

_JAVA_WS = re.compile(r"[ \t\n\x0b\f\r]+")


def is_risky_text(s):
    """Java: s.matches(RISKY_WORDS)."""
    return s is not None and _RISKY_RE.fullmatch(s) is not None


def _u16len(s):
    return len(s.encode("utf-16-le", "surrogatepass")) // 2


def _u16prefix(s, n):
    """Java s.substring(0, n) in UTF-16 units (may leave a lone high surrogate, like Java)."""
    b = s.encode("utf-16-le", "surrogatepass")[: 2 * n]
    return b.decode("utf-16-le", "surrogatepass")


def _jtrim(s):
    i, j = 0, len(s)
    while i < j and ord(s[i]) <= 0x20:
        i += 1
    while j > i and ord(s[j - 1]) <= 0x20:
        j -= 1
    return s[i:j]


def clean(s, max_len):
    if s is None:
        return ""
    s = s.replace("\n", " ").replace("\r", " ").replace('"', "'")
    s = _jtrim(_JAVA_WS.sub(" ", s))
    if _u16len(s) > max_len:
        s = _jtrim(_u16prefix(s, max_len - 1)) + "\u2026"
    return s


def element_line(id, role, label=None, value=None, checked=None, scrolls=False, enabled=True):
    b = "[%d] %s" % (id, role)
    if label is not None and len(label) > 0:
        b += ' "' + clean(label, 80) + '"'
    if value is not None:
        b += ' value="' + clean(value, 60) + '"'
    if checked is not None:
        b += " on" if checked else " off"
    if scrolls:
        b += " (scrolls)"
    if not enabled:
        b += " (disabled)"
    return b


def step_line(n, action, target=None, text=None):
    b = "%d. %s" % (n, action)
    if target is not None and len(target) > 0:
        b += ' "' + clean(target, 60) + '"'
    if text is not None and len(text) > 0:
        b += ' text="' + clean(text, 60) + '"'
    return b


def user(task, app, example, history, screen):
    b = "Task: " + clean(task, 300) + "\n"
    b += "App: " + ("unknown" if app is None or len(app) == 0 else clean(app, 60)) + "\n"
    if example:
        b += "Example from the owner:\n"
        for s in example:
            b += s + "\n"
    b += "Done so far:\n"
    if not history:
        b += "nothing yet\n"
    else:
        for s in history:
            b += s + "\n"
    b += "Screen:\n"
    for s in screen:
        b += s + "\n"
    b += "Reply with one JSON action."
    return b


def _q(s):
    out = ['"']
    for c in s:
        if c == '"' or c == "\\":
            out.append("\\" + c)
        elif c == "\n":
            out.append("\\n")
        elif ord(c) < 0x20:
            out.append(" ")
        else:
            out.append(c)
    out.append('"')
    return "".join(out)


def action(action, id=-1, text=None, dir=None, name=None, question=None, summary=None, risky=False):
    b = '{"action":' + _q(action)
    if id is not None and id >= 0:
        b += ',"id":%d' % id
    if text is not None:
        b += ',"text":' + _q(text)
    if dir is not None:
        b += ',"dir":' + _q(dir)
    if name is not None:
        b += ',"name":' + _q(name)
    if question is not None:
        b += ',"question":' + _q(question)
    if summary is not None:
        b += ',"summary":' + _q(summary)
    if risky:
        b += ',"risky":true'
    return b + "}"


def action_from_dict(d):
    """Canonical JSON from a parsed action dict."""
    return action(d.get("action", ""), int(d["id"]) if isinstance(d.get("id"), int) else -1,
                  d.get("text"), d.get("dir"), d.get("name"), d.get("question"), d.get("summary"),
                  bool(d.get("risky", False)))


def messages(task, app, example, history, screen, answer=None):
    m = [{"role": "system", "content": SYSTEM},
         {"role": "user", "content": user(task, app, example, history, screen)}]
    if answer is not None:
        m.append({"role": "assistant", "content": answer})
    return m


def chat_prompt(user_text, system=SYSTEM):
    """The exact string the phone tokenizes (special tokens included), ending where the model starts writing."""
    return (IM_START + "system\n" + system + IM_END + "\n"
            + IM_START + "user\n" + user_text + IM_END + "\n"
            + IM_START + "assistant\n")


# Chat template stored in the tiny test tokenizer (Qwen style, system message always given here).
CHAT_TEMPLATE = (
    "{%- for message in messages %}"
    "{{- '<|im_start|>' + message['role'] + '\\n' + message['content'] + '<|im_end|>' + '\\n' }}"
    "{%- endfor %}"
    "{%- if add_generation_prompt %}{{- '<|im_start|>assistant\\n' }}{%- endif %}"
)


# ---------------------------------------------------------------------------
# Fixture cases for the Java side: python pw_format.py  ->  fixtures/format_cases.json
FIXTURE_CASES = [
    {"name": "simple_no_example",
     "task": "Turn off read receipts", "app": "Chatter",
     "example": None, "history": [],
     "elements": [[0, "text", "Privacy", None, None, False, True],
                  [1, "switch", "Read receipts", None, True, False, True],
                  [2, "button", "Back", None, None, False, True]],
     "action": {"action": "tap", "id": 1}},
    {"name": "quotes_and_newlines",
     "task": "Draft a message to Sam:\n\"running late\"  \t ok?", "app": "",
     "example": None, "history": ['1. tap "Sam \'Sammy\' Lee"'],
     "elements": [[3, "input", "Message", "", None, False, True],
                  [4, "button", "Send", None, None, False, True],
                  [5, "text", "Line one\nLine \"two\"\r\nthree", None, None, False, True]],
     "action": {"action": "type", "id": 3, "text": "I'm \"running\" late\nsorry \\ bye\t!"}},
    {"name": "long_labels_truncate",
     "task": "x" * 320, "app": "A very long application name that keeps going and going past sixty chars",
     "example": None, "history": [],
     "elements": [[7, "item", "Newsletter: " + "the quick brown fox jumps over the lazy dog " * 3, "value " * 15, None, False, True],
                  [8, "text", "exactly eighty characters label padding padding padding padding padding paddi", None, None, False, True]],
     "action": {"action": "scroll", "id": 7, "dir": "down"}},
    {"name": "unicode_emoji",
     "task": "Hide chats from Zoë 🎉 older than 6 months", "app": "Snäpchat ✨",
     "example": None, "history": [],
     "elements": [[1, "item", "Zoë 🎉 · ¿Qué tal? · 7mo", None, None, False, True],
                  [2, "item", "李雷 · 你好 · 2d", None, None, False, True],
                  [3, "image", "a" + "🙂" * 40, None, None, False, True]],
     "action": {"action": "long_press", "id": 1, "risky": False}},
    {"name": "checked_on_off_disabled_scrolls",
     "task": "Turn on dark mode", "app": "Settings",
     "example": None, "history": [],
     "elements": [[0, "switch", "Dark mode", None, False, False, True],
                  [1, "checkbox", "Remember me", None, True, False, False],
                  [2, "list", "Options", None, None, True, True],
                  [3, "button", "", None, None, False, False],
                  [4, "tab", None, None, None, False, True]],
     "action": {"action": "tap", "id": 0}},
    {"name": "example_present",
     "task": "Cancel my Streamly subscription", "app": "Streamly",
     "example": ["1. tap \"Account\"", "2. tap \"Membership\"", "3. tap \"End membership\"",
                 "4. tap \"Confirm cancellation\""],
     "history": ["1. tap \"Profile\""],
     "elements": [[0, "text", "Profile", None, None, False, True],
                  [1, "item", "Plan & billing", None, None, False, True],
                  [2, "button", "Sign out", None, None, False, True]],
     "action": {"action": "tap", "id": 1}},
    {"name": "risky_confirm",
     "task": "finish canceling this subscription", "app": "Tunes+",
     "example": None, "history": [],
     "elements": [[0, "text", "Cancel your plan?", None, None, False, True],
                  [1, "button", "Keep plan", None, None, False, True],
                  [2, "button", "Cancel plan", None, None, False, True]],
     "action": {"action": "tap", "id": 2, "risky": True}},
    {"name": "ask_action",
     "task": "Message Alex", "app": "Chatter",
     "example": None, "history": [],
     "elements": [[0, "item", "Alex Kim", None, None, False, True],
                  [1, "item", "Alex Rivera", None, None, False, True]],
     "action": {"action": "ask", "question": "Which Alex: \"Alex Kim\" or Alex Rivera?"}},
    {"name": "done_action_history",
     "task": "Log 8 glasses of water", "app": "Hydro",
     "example": None,
     "history": ['1. tap "Add entry"', '2. type "Amount" text="8"', '3. tap "Save"', "4. back"],
     "elements": [[0, "text", "Today: 8 glasses", None, None, False, True]],
     "action": {"action": "done", "summary": "Logged 8 glasses.\nAll set"}},
    {"name": "other_actions",
     "task": "Open Maps", "app": None,
     "example": [], "history": [],
     "elements": [[0, "button", "Phone", None, None, False, True]],
     "action": {"action": "open_app", "name": "Maps"}},
    {"name": "control_chars",
     "task": "a\u0001b\u000bc\u00a0d", "app": "Ctl",
     "example": None, "history": [],
     "elements": [[0, "text", "\u0007bell\u001f", "\u0000", None, False, True]],
     "action": {"action": "wait", "summary": "ctl\u0001\u001f\u007f"}},
]

STEP_CASES = [
    [1, "tap", "Settings", None], [2, "type", "Search", "dark mode"], [3, "back", None, None],
    [4, "scroll down", "Chats", None], [5, "type", "Message", 'say "hi"\nthere'],
    [12, "long_press", "x" * 70, "y" * 70], [3, "tap", "", ""],
]

RISKY_CASES = ["Send", "Cancel plan", "Keep plan", "Unfollow", "Following", "Sign out now", "Signout",
               "Delete chat", "Deleted items", "Backend", "End membership", "Clear", "ARCHIVE", "Save",
               "Log out", "Confirm cancellation", "Order history", "Weekend", "Hide chat", "Pay $5"]


def build_fixtures():
    cases = []
    for c in FIXTURE_CASES:
        screen = [element_line(*e) for e in c["elements"]]
        u = user(c["task"], c["app"], c["example"], c["history"], screen)
        a = c["action"]
        act = action(a["action"], a.get("id", -1), a.get("text"), a.get("dir"), a.get("name"),
                     a.get("question"), a.get("summary"), a.get("risky", False))
        cases.append(dict(c, expected_screen=screen, expected_user=u, expected_action=act,
                          expected_chat_prompt=chat_prompt(u)))
    return {
        "note": "elements are [id, role, label, value, checked, scrolls, enabled]; "
                "steps are [n, action, target, text]; risky = Java s.matches(RISKY_WORDS)",
        "system": SYSTEM,
        "cases": cases,
        "step_cases": [{"args": s, "expected": step_line(*s)} for s in STEP_CASES],
        "clean_cases": [{"s": s, "max": m, "expected": clean(s, m)} for s, m in [
            ("  a \t b\n\nc  ", 80), ('say "hi"', 80), ("abcdef", 4), ("ab   cdef", 4), ("ab cdefg", 3),
            ("🙂🙂🙂🙂", 5), ("\u00a0x\u00a0", 80), (None, 10)]],
        "risky_cases": [{"s": s, "expected": is_risky_text(s)} for s in RISKY_CASES],
    }


if __name__ == "__main__":
    import json, os
    out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures", "format_cases.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8") as f:
        json.dump(build_fixtures(), f, ensure_ascii=False, indent=1)
    print("wrote", out)
