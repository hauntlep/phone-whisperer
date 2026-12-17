package com.phonewhisperer;

import android.graphics.Bitmap;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** The see-think-act loop for free-form commands. */
public final class Agent {
    private final WhisperService svc;
    private final Actuator act;
    private final Overlay ov;
    private final Brain brain;

    public Agent(WhisperService s, Brain b) { svc = s; act = s.actuator(); ov = s.overlay(); brain = b; }

    public void run(String command, Shortcut example) {
        String task = command;
        List<String> exampleLines = example != null ? example.exampleLines() : null;
        List<String> hist = new ArrayList<>();
        boolean local = brain instanceof LocalBrain;
        int budget = local ? 3500 : 9000;
        int max = svc.prefs().maxSteps();
        RunLog.Run run = svc.runLog().start(command, null, brain.name(), "agent");
        String outcome = "failed", summary = null;
        double auto = -0.5;
        int badJson = 0;
        String lastAction = null;
        int repeats = 0;
        try {
            for (int step = 1; step <= max; step++) {
                Screen sc = Screen.capture(svc);
                if (sc.root == null) { Util.sleep(700); sc = Screen.capture(svc); }
                String app = sc.pkg.length() > 0 ? act.appLabel(sc.pkg) : "home screen";
                if (run.app == null) run.app = app;
                Bitmap shot = brain.seesImages() ? svc.screenshot() : null;
                String user = Prompt.user(task, app, exampleLines, hist, sc.lines(budget));
                ov.status("Step " + step + ": thinking (" + brain.name() + ")…  tap ■ to stop");
                String raw;
                try {
                    raw = brain.complete(Prompt.SYSTEM, user, shot);
                } catch (Util.Stopped s) {
                    throw s;
                } catch (Exception e) {
                    summary = "The brain didn't answer: " + Util.clip(e.getMessage(), 160);
                    break;
                }
                String js = Util.firstJsonObject(raw);
                JSONObject a = null;
                try { if (js != null) a = new JSONObject(js); } catch (Exception ignored) { }
                if (a == null || a.optString("action").length() == 0) {
                    RunLog.Step l = new RunLog.Step();
                    l.user = user; l.assistant = raw == null ? "" : raw.trim(); l.ok = false;
                    run.steps.add(l);
                    if (++badJson >= 2) { summary = "The model's answers didn't make sense, so I stopped."; break; }
                    continue;
                }
                badJson = 0;
                String kind = a.optString("action");
                int id = a.optInt("id", -1);
                Screen.El el = sc.byId(id);
                boolean risky = a.optBoolean("risky", false) || (el != null && el.label.matches(Prompt.RISKY_WORDS));
                String canon = canonical(a, kind, id, risky);
                if (canon.equals(lastAction)) { if (++repeats >= 3) { summary = "I was repeating the same step, so I stopped."; break; } }
                else repeats = 0;
                lastAction = canon;

                RunLog.Step l = new RunLog.Step();
                l.user = user;
                l.assistant = canon;
                l.usable = !kind.endsWith("_xy");
                run.steps.add(l);

                if ("done".equals(kind)) { outcome = "done"; auto = 0.5; summary = a.optString("summary", "Done."); break; }
                if ("ask".equals(kind)) {
                    String q = a.optString("question", "What should I do?");
                    String ans = ov.askText(Util.clip(q, 120), "Your answer", "");
                    if (ans == null || ans.trim().length() == 0) { outcome = "asked"; auto = 0; summary = "Stopped at a question: " + q; break; }
                    task = task + " (Owner's answer: " + ans.trim() + ")";
                    hist.add(Prompt.stepLine(hist.size() + 1, "ask", null, q));
                    continue;
                }
                String desc = describe(kind, el, a);
                if (risky) {
                    List<String> plan = new ArrayList<>();
                    plan.add(desc);
                    plan.add("For: " + Util.clip(command, 100));
                    if (!ov.confirm("Okay to do this?", plan, "Do it")) { outcome = "stopped"; auto = 0; summary = "You stopped me before: " + desc; break; }
                }
                ov.status("Step " + step + ": " + desc);
                boolean ok = perform(kind, el, a, sc, shot);
                if (!ok) { l.ok = false; }
                hist.add(historyLine(hist.size() + 1, kind, el, a));
                Util.sleep("open_app".equals(kind) ? 1800 : "wait".equals(kind) ? 1500 : 900);
                if (step == max) summary = "I hit the limit of " + max + " steps.";
            }
        } catch (Util.Stopped s) {
            outcome = "stopped";
            auto = 0;
            summary = "Stopped.";
        } finally {
            svc.runLog().finish(run, outcome, auto);
        }
        if (summary == null) summary = "Finished.";
        ov.note(summary);
        if (!run.steps.isEmpty()) ov.rate(summary, run);
    }

    private static String canonical(JSONObject a, String kind, int id, boolean risky) {
        if (kind.endsWith("_xy")) return a.toString();
        return Prompt.action(kind, id, a.has("text") ? a.optString("text") : null, a.has("dir") ? a.optString("dir") : null,
                a.has("name") ? a.optString("name") : null, a.has("question") ? a.optString("question") : null,
                a.has("summary") ? a.optString("summary") : null, risky);
    }

    private static String describe(String kind, Screen.El el, JSONObject a) {
        String t = el != null ? " \"" + Util.clip(el.label, 40) + "\"" : "";
        switch (kind) {
            case "tap": return "Tap" + t;
            case "long_press": return "Press and hold" + t;
            case "type": return "Type \"" + Util.clip(a.optString("text"), 40) + "\" into" + t;
            case "scroll": return "Scroll " + a.optString("dir", "down") + t;
            case "open_app": return "Open " + a.optString("name");
            case "back": return "Go back";
            case "home": return "Go home";
            case "wait": return "Wait";
            case "tap_xy": return "Tap a spot in the picture";
            case "long_press_xy": return "Press and hold a spot in the picture";
            default: return kind;
        }
    }

    static String historyLine(int n, String kind, Screen.El el, JSONObject a) {
        String label = el != null ? el.label : null;
        if ("scroll".equals(kind)) return Prompt.stepLine(n, "scroll " + a.optString("dir", "down"), label, null);
        if ("open_app".equals(kind)) return Prompt.stepLine(n, "open_app", a.optString("name"), null);
        if ("type".equals(kind)) return Prompt.stepLine(n, "type", label, a.optString("text"));
        if (kind.endsWith("_xy")) return Prompt.stepLine(n, kind.replace("_xy", ""), "spot " + a.optInt("x") + "," + a.optInt("y"), null);
        return Prompt.stepLine(n, kind, label, null);
    }

    private boolean perform(String kind, Screen.El el, JSONObject a, Screen sc, Bitmap shot) {
        switch (kind) {
            case "tap": return el != null && act.tap(el);
            case "long_press": return el != null && act.longPress(el);
            case "type": return el != null && act.type(el, a.optString("text"));
            case "scroll": return act.scroll(el, !"up".equals(a.optString("dir", "down")), sc);
            case "back": return act.back();
            case "home": return act.home();
            case "open_app": return act.openApp(a.optString("name")) != null;
            case "wait": return true;
            case "tap_xy":
            case "long_press_xy": {
                if (shot == null) return false;
                float scale = sc.width / (float) Math.min(720, shot.getWidth());
                if (shot.getWidth() <= 720) scale = sc.width / (float) shot.getWidth();
                int x = Math.round(a.optInt("x") * scale), y = Math.round(a.optInt("y") * scale);
                return "tap_xy".equals(kind) ? act.tapXY(x, y) : act.press(x, y, 800);
            }
            default: return false;
        }
    }
}
