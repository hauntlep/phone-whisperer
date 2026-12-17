package com.phonewhisperer;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Plays a saved shortcut back, and repeats list shortcuts over the rows the owner picks. No AI needed. */
public final class Replayer {
    private final WhisperService svc;
    private final Actuator act;
    private final Overlay ov;

    public Replayer(WhisperService s) { svc = s; act = s.actuator(); ov = s.overlay(); }

    public void run(Shortcut s, String command) {
        String task = command == null || command.length() == 0 ? s.name : command;
        RunLog.Run run = svc.runLog().start(task, s.app, "shortcut", "shortcut");
        String outcome = "failed";
        double auto = -0.5;
        try {
            openAppIfNeeded(s);
            if (!s.isList()) {
                if (s.risky()) {
                    List<String> plan = new ArrayList<>();
                    for (Shortcut.Step st : s.steps) plan.add(st.describe() + (st.risky ? "  ⚠" : ""));
                    if (!ov.confirm("Run \"" + s.name + "\"?", plan, "Do it")) { outcome = "stopped"; auto = 0; return; }
                }
                List<String> hist = new ArrayList<>();
                for (int i = 0; i < s.steps.size(); i++) {
                    ov.status("Step " + (i + 1) + " of " + s.steps.size() + ": " + s.steps.get(i).describe());
                    if (!exec(s, i, task, hist, run)) {
                        ov.note("I stopped at step " + (i + 1) + " (" + s.steps.get(i).describe() + ") because the screen looked different from when you showed me.");
                        return;
                    }
                }
                outcome = "done";
                auto = 1;
                ov.note("Ran \"" + s.name + "\".");
                ov.rate("Ran \"" + s.name + "\".", run);
            } else {
                int[] res = runList(s, task, run);
                if (res == null) { outcome = "stopped"; auto = 0; return; }
                outcome = res[0] == res[1] ? "done" : "failed";
                auto = res[1] == 0 ? 0 : (2.0 * res[0] / res[1]) - 1;
                String msg = "Done " + res[0] + " of " + res[1] + " rows for \"" + s.name + "\"." + (res[2] > 0 ? " " + res[2] + " are gone from the list now." : "");
                ov.note(msg);
                ov.rate(msg, run);
            }
            s.runs++;
            svc.shortcuts().save(s);
        } finally {
            svc.runLog().finish(run, outcome, auto);
        }
    }

    private void openAppIfNeeded(Shortcut s) {
        if (s.pkg == null) return;
        Screen sc = Screen.capture(svc);
        if (s.pkg.equals(sc.pkg)) return;
        if (s.app != null) {
            ov.status("Opening " + s.app + "…");
            act.openApp(s.app);
            for (int i = 0; i < 20; i++) {
                Util.sleep(300);
                if (s.pkg.equals(Screen.capture(svc).pkg)) break;
            }
            Util.sleep(800);
        }
    }

    /** Runs one step; logs it as a training example. */
    private boolean exec(Shortcut s, int i, String task, List<String> hist, RunLog.Run run) {
        Shortcut.Step st = s.steps.get(i);
        long until = System.currentTimeMillis() + 6000;
        while (true) {
            Screen sc = Screen.capture(svc);
            Screen.El target = null;
            boolean ok;
            String kind = st.kind;
            if ("back".equals(kind)) ok = act.back();
            else if ("home".equals(kind)) ok = act.home();
            else if ("enter".equals(kind)) ok = act.enter();
            else if ("swipe".equals(kind)) {
                float[] p = new float[st.path.length];
                for (int k = 0; k < p.length; k += 2) { p[k] = st.path[k] * sc.width; p[k + 1] = st.path[k + 1] * sc.height; }
                ok = act.path(p, Math.max(200, Math.min(st.ms, 800)));
            } else {
                target = locate(st, sc);
                if (target == null && "type".equals(kind)) target = sc.firstEditable();
                if (target == null) {
                    // Unlabelled targets (apps that draw their own screens): use the spot, if the screen looks the same.
                    Rect box = st.boxOn(sc.width, sc.height);
                    boolean same = Screen.similarity(new HashSet<>(st.sig), sc.signature()) >= 0.4;
                    if (box != null && (st.label == null || st.label.length() == 0) && same && !"type".equals(kind)) {
                        ok = "long_press".equals(kind) ? act.press(box.centerX(), box.centerY(), Math.max(650, st.ms)) : act.tapXY(box.centerX(), box.centerY());
                        logStep(run, task, s, hist, sc, null, st);
                        hist.add(st.promptLine(hist.size() + 1));
                        Util.sleep(700);
                        return ok;
                    }
                    if (System.currentTimeMillis() > until) return false;
                    Util.sleep(400);
                    continue;
                }
                if ("type".equals(kind)) ok = act.type(target, st.text == null ? "" : st.text);
                else if ("long_press".equals(kind)) ok = act.longPress(target);
                else ok = act.tap(target);
            }
            logStep(run, task, s, hist, sc, target, st);
            hist.add(st.promptLine(hist.size() + 1));
            Util.sleep(700);
            return ok;
        }
    }

    static Screen.El locate(Shortcut.Step st, Screen sc) {
        Screen.El e = null;
        if (st.label != null && st.label.length() > 0) {
            e = sc.find(st.label, st.viewId);
            if (e == null) e = sc.find(st.label, null);
        } else if (st.viewId != null) e = sc.find("", st.viewId);
        return e;
    }

    private void logStep(RunLog.Run run, String task, Shortcut s, List<String> hist, Screen sc, Screen.El target, Shortcut.Step st) {
        RunLog.Step l = new RunLog.Step();
        l.user = Prompt.user(task, s.app, s.exampleLines(), hist, sc.lines(4000));
        String k = st.kind;
        if ("back".equals(k) || "home".equals(k)) l.assistant = Prompt.action(k, -1, null, null, null, null, null, false);
        else if (target != null && ("tap".equals(k) || "long_press".equals(k)))
            l.assistant = Prompt.action(k, target.id, null, null, null, null, null, target.label.matches(Prompt.RISKY_WORDS));
        else if (target != null && "type".equals(k)) l.assistant = Prompt.action("type", target.id, st.text, null, null, null, null, false);
        else { l.assistant = "{}"; l.usable = false; }
        if (target != null && target.id > 400) l.usable = false;
        run.steps.add(l);
    }

    // ------------------------------------------------------------------ lists

    private Screen.El findList(Shortcut.Step it, Screen sc) {
        Screen.El best = null;
        for (Screen.El e : sc.els) {
            if (!e.scrolls) continue;
            if (it.listViewId != null && it.listViewId.equals(e.viewId)) return e;
            if (best == null && it.listCls != null && it.listCls.equals(e.cls)) best = e;
        }
        return best != null ? best : sc.biggestList();
    }

    private static List<String> rows(AccessibilityNodeInfo list) {
        List<String> out = new ArrayList<>();
        if (list == null) return out;
        for (int i = 0; i < list.getChildCount(); i++) {
            AccessibilityNodeInfo ch = list.getChild(i);
            if (ch == null || !ch.isVisibleToUser()) continue;
            String t = Screen.childText(ch, 200);
            if (t.length() > 0) out.add(t);
        }
        return out;
    }

    /** Returns {done, total, gone} or null if the owner stopped. */
    private int[] runList(Shortcut s, String task, RunLog.Run run) {
        Shortcut.Step it = s.steps.get(s.itemStep);
        Screen sc = Screen.capture(svc);
        if (Screen.similarity(new HashSet<>(it.sig), sc.signature()) < 0.5) {
            List<String> hist = new ArrayList<>();
            for (int i = 0; i < s.itemStep; i++) {
                ov.status("Getting to the list: " + s.steps.get(i).describe());
                if (!exec(s, i, task, hist, run)) { ov.note("I couldn't get to the list the way you showed me."); return new int[]{0, 0, 0}; }
            }
            Util.sleep(600);
        }
        // Collect the rows.
        ov.status("Reading the list…");
        List<String> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int stale = 0;
        for (int k = 0; k < 30 && stale < 2; k++) {
            sc = Screen.capture(svc);
            Screen.El list = findList(it, sc);
            if (list == null) break;
            int before = items.size();
            for (String r : rows(list.node)) if (seen.add(r)) items.add(r);
            stale = items.size() == before ? stale + 1 : 0;
            if (items.size() >= 300) break;
            if (!act.scroll(list, true, sc)) break;
            Util.sleep(500);
        }
        scrollToTop(it);
        if (items.isEmpty()) { ov.note("I couldn't read the rows in that list."); return new int[]{0, 0, 0}; }
        boolean[] pre = preselect(s, task, items);
        List<Integer> chosen = ov.chooseItems("Which rows?", items, pre, new Overlay.ItemFilter() {
            public boolean[] apply(String kind, List<String> its) { return filter(kind, its); }
        });
        if (chosen == null || chosen.isEmpty()) return null;
        List<String> plan = new ArrayList<>();
        for (int i = s.itemStep; i < s.steps.size(); i++) {
            Shortcut.Step st = s.steps.get(i);
            plan.add((i == s.itemStep ? "On each row: " : "") + st.describe() + (st.risky ? "  ⚠" : ""));
        }
        plan.add(chosen.size() + " rows, starting with \"" + Util.clip(items.get(chosen.get(0)), 50) + "\"");
        if (!ov.confirm("Repeat on " + chosen.size() + " rows?", plan, "Do it")) return null;
        int done = 0, gone = 0;
        for (int n = 0; n < chosen.size(); n++) {
            String row = items.get(chosen.get(n));
            ov.status("Row " + (n + 1) + " of " + chosen.size() + ": " + Util.clip(row, 40));
            if (!doRow(s, it, row, task, run)) {
                int c = ov.choose("This row didn't work", "\"" + Util.clip(row, 60) + "\": the screen looked different from when you showed me.", "Skip it", "Stop all");
                if (c != 0) break;
                continue;
            }
            done++;
            sc = Screen.capture(svc);
            Screen.El list = findList(it, sc);
            if (list != null && !rows(list.node).contains(row)) gone++;
        }
        return new int[]{done, chosen.size(), gone};
    }

    private void scrollToTop(Shortcut.Step it) {
        for (int k = 0; k < 40; k++) {
            Screen sc = Screen.capture(svc);
            Screen.El list = findList(it, sc);
            if (list == null || !list.node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) break;
            Util.sleep(250);
        }
        Util.sleep(300);
    }

    private boolean doRow(Shortcut s, Shortcut.Step it, String row, String task, RunLog.Run run) {
        AccessibilityNodeInfo item = null;
        for (int pass = 0; pass < 2 && item == null; pass++) {
            for (int k = 0; k < 40 && item == null; k++) {
                Screen sc = Screen.capture(svc);
                Screen.El list = findList(it, sc);
                if (list == null) return false;
                for (int i = 0; i < list.node.getChildCount(); i++) {
                    AccessibilityNodeInfo ch = list.node.getChild(i);
                    if (ch != null && ch.isVisibleToUser() && row.equals(Screen.childText(ch, 200))) { item = ch; break; }
                }
                if (item == null && !act.scroll(list, true, sc)) break;
                if (item == null) Util.sleep(400);
            }
            if (item == null) scrollToTop(it);
        }
        if (item == null) return false;
        Rect r = new Rect();
        item.getBoundsInScreen(r);
        float ox = it.itemOffset != null ? it.itemOffset[0] : 0.5f, oy = it.itemOffset != null ? it.itemOffset[1] : 0.5f;
        int x = r.left + Math.round(ox * r.width()), y = r.top + Math.round(oy * r.height());
        Screen sc = Screen.capture(svc);
        Screen.El target = sc.at(x, y);
        List<String> hist = new ArrayList<>();
        for (int i = 0; i < s.itemStep; i++) hist.add(s.steps.get(i).promptLine(hist.size() + 1));
        if ("long_press".equals(it.kind)) {
            if (target != null && target.longClickable) act.longPress(target); else act.press(x, y, Math.max(650, it.ms));
        } else {
            if (target != null && target.bounds.contains(x, y) && (target.clickable || target.node.getParent() != null)) act.tap(target); else act.tapXY(x, y);
        }
        logStep(run, task, s, hist, sc, target, it);
        hist.add(it.promptLine(hist.size() + 1));
        Util.sleep(800);
        for (int i = s.itemStep + 1; i < s.steps.size(); i++) {
            ov.status("Step " + (i + 1) + ": " + s.steps.get(i).describe());
            if (!exec(s, i, task, hist, run)) { backToList(it); return false; }
        }
        Util.sleep(500);
        backToList(it);
        return true;
    }

    private void backToList(Shortcut.Step it) {
        for (int k = 0; k < 3; k++) {
            Screen sc = Screen.capture(svc);
            if (Screen.similarity(new HashSet<>(it.sig), sc.signature()) >= 0.4 && findList(it, sc) != null) return;
            act.back();
            Util.sleep(700);
        }
    }

    // ------------------------------------------------------------------ picking rows

    static boolean[] filter(String kind, List<String> items) {
        boolean[] b = new boolean[items.size()];
        Calendar now = Calendar.getInstance();
        for (int i = 0; i < b.length; i++) {
            if ("all".equals(kind)) b[i] = true;
            else if (kind.startsWith("age")) {
                int want = Integer.parseInt(kind.substring(3));
                int d = Age.days(items.get(i), now);
                b[i] = d >= want;
            } else if (kind.startsWith("text:")) {
                b[i] = items.get(i).toLowerCase().contains(kind.substring(5).toLowerCase());
            }
        }
        return b;
    }

    private boolean[] preselect(Shortcut s, String task, List<String> items) {
        String t = task.toLowerCase();
        if (t.matches(".*\\b(a|one|1|over a|more than a|over 1|than 1) years?\\b.*") || t.contains("year")) return filter("age365", items);
        if (t.contains("month")) return filter("age30", items);
        if (t.matches(".*\\b(all|every|everything)\\b.*")) return filter("all", items);
        Brain b = svc.brain();
        if (b == null) return new boolean[items.size()];
        ov.status("Asking " + b.name() + " which rows match…");
        try {
            StringBuilder u = new StringBuilder("The owner wants: " + task + "\nList rows:\n");
            for (int i = 0; i < items.size() && i < 150; i++) u.append(i).append(": ").append(Util.clip(items.get(i), 100)).append('\n');
            u.append("Reply with JSON {\"rows\":[numbers]} listing the rows the request applies to.");
            String r = b.complete("You pick which rows of a phone list match the owner's request. Reply with JSON only.", u.toString(), null);
            String j = Util.firstJsonObject(r);
            boolean[] out = new boolean[items.size()];
            if (j != null) {
                JSONArray a = new JSONObject(j).optJSONArray("rows");
                if (a != null) for (int i = 0; i < a.length(); i++) { int k = a.optInt(i, -1); if (k >= 0 && k < out.length) out[k] = true; }
            }
            return out;
        } catch (Exception e) {
            return new boolean[items.size()];
        }
    }
}
