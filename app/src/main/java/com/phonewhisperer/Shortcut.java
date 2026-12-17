package com.phonewhisperer;

import android.graphics.Rect;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** A task the owner showed once: the steps, and (optionally) which step picks an item from a list. */
public final class Shortcut {
    public static final class Step {
        public String kind;          // tap, long_press, swipe, type, back, home, enter
        public float[] path;         // finger path, as fractions of the screen (x,y,x,y...)
        public long ms;              // how long the finger was down
        public String label = "", viewId, role;
        public float[] box;          // target bounds as fractions (l,t,r,b)
        public String text;          // for type
        public List<String> sig = new ArrayList<>();     // labels on screen before the step
        public List<String> screen = new ArrayList<>();  // element lines before the step (training data)
        public int elId = -1;        // the target's id in screen
        public String pkg;
        public boolean risky;
        // List item step only:
        public String itemText, listViewId, listCls;
        public float[] itemOffset;   // where in the item the finger went (fractions of the item box)

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject().put("kind", kind).put("ms", ms).put("label", label).put("risky", risky).put("elId", elId);
            if (path != null) o.put("path", arr(path));
            if (box != null) o.put("box", arr(box));
            if (viewId != null) o.put("viewId", viewId);
            if (role != null) o.put("role", role);
            if (text != null) o.put("text", text);
            if (pkg != null) o.put("pkg", pkg);
            o.put("sig", new JSONArray(sig)).put("screen", new JSONArray(screen));
            if (itemText != null) {
                o.put("itemText", itemText);
                if (listViewId != null) o.put("listViewId", listViewId);
                if (listCls != null) o.put("listCls", listCls);
                if (itemOffset != null) o.put("itemOffset", arr(itemOffset));
            }
            return o;
        }

        static Step fromJson(JSONObject o) throws Exception {
            Step s = new Step();
            s.kind = o.getString("kind");
            s.ms = o.optLong("ms", 60);
            s.label = o.optString("label", "");
            s.risky = o.optBoolean("risky", false);
            s.elId = o.optInt("elId", -1);
            s.path = farr(o.optJSONArray("path"));
            s.box = farr(o.optJSONArray("box"));
            s.viewId = o.has("viewId") ? o.getString("viewId") : null;
            s.role = o.has("role") ? o.getString("role") : null;
            s.text = o.has("text") ? o.getString("text") : null;
            s.pkg = o.has("pkg") ? o.getString("pkg") : null;
            s.sig = strs(o.optJSONArray("sig"));
            s.screen = strs(o.optJSONArray("screen"));
            if (o.has("itemText")) {
                s.itemText = o.getString("itemText");
                s.listViewId = o.has("listViewId") ? o.getString("listViewId") : null;
                s.listCls = o.has("listCls") ? o.getString("listCls") : null;
                s.itemOffset = farr(o.optJSONArray("itemOffset"));
            }
            return s;
        }

        /** How this step reads in prompts ("Example from the owner" / "Done so far"). */
        public String promptLine(int n) {
            if ("back".equals(kind) || "home".equals(kind)) return Prompt.stepLine(n, kind, null, null);
            if ("enter".equals(kind)) return Prompt.stepLine(n, "tap", "Enter", null);
            if ("swipe".equals(kind)) return Prompt.stepLine(n, "scroll " + (path != null && path.length >= 4 && path[path.length - 1] < path[1] ? "down" : "up"), label, null);
            return Prompt.stepLine(n, kind, label, "type".equals(kind) ? text : null);
        }

        public String describe() {
            String what = "long_press".equals(kind) ? "Press and hold" : "type".equals(kind) ? "Type" : "swipe".equals(kind) ? "Swipe"
                    : "back".equals(kind) ? "Go back" : "home".equals(kind) ? "Go home" : "enter".equals(kind) ? "Press Enter" : "Tap";
            String t = label != null && label.length() > 0 ? " \"" + Util.clip(label, 40) + "\"" : (box != null ? " a spot on the screen" : "");
            if (itemText != null) t = " the list item";
            return what + t + ("type".equals(kind) && text != null ? ": " + Util.clip(text, 40) : "");
        }

        public Rect boxOn(int w, int h) {
            if (box == null) return null;
            return new Rect(Math.round(box[0] * w), Math.round(box[1] * h), Math.round(box[2] * w), Math.round(box[3] * h));
        }
    }

    public String id, name, pkg, app;
    public long created;
    public int runs;
    public final List<Step> steps = new ArrayList<>();
    public int itemStep = -1;              // index of the step that picks a list item, or -1
    public String filterKind = "ask";      // all, age365, age30, text:<words>, ai:<words>, ask
    public List<String> finalScreen = new ArrayList<>();

    public boolean isList() { return itemStep >= 0; }

    public boolean risky() {
        for (Step s : steps) if (s.risky) return true;
        return false;
    }

    public String summary() {
        String s = steps.size() + " steps" + (app != null ? " in " + app : "");
        if (isList()) s += ", repeats over a list";
        return s;
    }

    public List<String> exampleLines() {
        List<String> out = new ArrayList<>();
        int n = 1;
        for (Step s : steps) out.add(s.promptLine(n++));
        return out;
    }

    public JSONObject toJson() throws Exception {
        JSONArray st = new JSONArray();
        for (Step s : steps) st.put(s.toJson());
        JSONObject o = new JSONObject().put("id", id).put("name", name).put("created", created).put("runs", runs)
                .put("itemStep", itemStep).put("filter", filterKind).put("steps", st).put("finalScreen", new JSONArray(finalScreen));
        if (pkg != null) o.put("pkg", pkg);
        if (app != null) o.put("app", app);
        return o;
    }

    public static Shortcut fromJson(JSONObject o) throws Exception {
        Shortcut s = new Shortcut();
        s.id = o.getString("id");
        s.name = o.getString("name");
        s.created = o.optLong("created");
        s.runs = o.optInt("runs");
        s.itemStep = o.optInt("itemStep", -1);
        s.filterKind = o.optString("filter", "ask");
        s.pkg = o.has("pkg") ? o.getString("pkg") : null;
        s.app = o.has("app") ? o.getString("app") : null;
        JSONArray st = o.getJSONArray("steps");
        for (int i = 0; i < st.length(); i++) s.steps.add(Step.fromJson(st.getJSONObject(i)));
        s.finalScreen = strs(o.optJSONArray("finalScreen"));
        return s;
    }

    static JSONArray arr(float[] f) throws Exception {
        JSONArray a = new JSONArray();
        for (float x : f) a.put((double) x);
        return a;
    }

    static float[] farr(JSONArray a) {
        if (a == null) return null;
        float[] f = new float[a.length()];
        for (int i = 0; i < f.length; i++) f[i] = (float) a.optDouble(i);
        return f;
    }

    static List<String> strs(JSONArray a) {
        List<String> l = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) l.add(a.optString(i));
        return l;
    }

    /** Word overlap between a command and this shortcut's name, 0..1. */
    public double match(String command) {
        return wordOverlap(command, name);
    }

    public static double wordOverlap(String a, String b) {
        java.util.Set<String> wa = words(a), wb = words(b);
        if (wa.isEmpty() || wb.isEmpty()) return 0;
        int inter = 0;
        for (String w : wa) if (wb.contains(w)) inter++;
        return inter / (double) Math.max(wa.size(), wb.size());
    }

    private static final java.util.Set<String> STOP = new java.util.HashSet<>(java.util.Arrays.asList(
            "the", "a", "an", "my", "me", "to", "of", "and", "in", "on", "for", "i", "please", "hey", "all", "this", "that", "it", "with"));

    static java.util.Set<String> words(String s) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String w : s.toLowerCase().split("[^a-z0-9]+")) {
            if (w.length() < 2 || STOP.contains(w)) continue;
            if (w.endsWith("ing") && w.length() > 5) w = w.substring(0, w.length() - 3);
            else if (w.endsWith("s") && w.length() > 3) w = w.substring(0, w.length() - 1);
            out.add(w);
        }
        return out;
    }
}
