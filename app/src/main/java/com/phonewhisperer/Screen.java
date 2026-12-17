package com.phonewhisperer;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A snapshot of the app on screen, flattened into the numbered element list the planner reads. */
public final class Screen {
    public static final class El {
        public int id;
        public AccessibilityNodeInfo node;
        public String role, label = "", value, viewId, cls;
        public Boolean checked;
        public boolean scrolls, enabled = true, clickable, longClickable, editable;
        public final Rect bounds = new Rect();
        public El parentEl;

        public String line() { return Prompt.elementLine(id, role, label, value, checked, scrolls, enabled); }
        public int cx() { return bounds.centerX(); }
        public int cy() { return bounds.centerY(); }
    }

    public final List<El> els = new ArrayList<>();
    public String pkg = "";
    public int width, height;
    public AccessibilityNodeInfo root;

    private static final int MAX_ELS = 160;

    /** Finds the app window under our overlay and reads it. */
    public static Screen capture(AccessibilityService s) {
        Screen sc = new Screen();
        android.util.DisplayMetrics dm = s.getResources().getDisplayMetrics();
        sc.width = dm.widthPixels;
        sc.height = dm.heightPixels;
        AccessibilityNodeInfo root = null;
        String own = s.getPackageName();
        try {
            List<AccessibilityWindowInfo> ws = s.getWindows();
            // Windows come top first. Prefer the focused app window, else the top app window.
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r == null || own.contentEquals(r.getPackageName() == null ? "" : r.getPackageName())) continue;
                if (w.isFocused() || w.isActive()) { root = r; break; }
                if (root == null) root = r;
            }
        } catch (Exception ignored) { }
        if (root == null) {
            AccessibilityNodeInfo r = s.getRootInActiveWindow();
            if (r != null && !own.contentEquals(r.getPackageName() == null ? "" : r.getPackageName())) root = r;
        }
        sc.root = root;
        if (root == null) return sc;
        sc.pkg = root.getPackageName() == null ? "" : root.getPackageName().toString();
        sc.walk(root, null, 0);
        return sc;
    }

    private void walk(AccessibilityNodeInfo n, El parent, int depth) {
        if (n == null || els.size() >= MAX_ELS || depth > 40) return;
        if (!n.isVisibleToUser()) return;
        El me = null;
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        String text = Util.norm(n.getText());
        String desc = Util.norm(n.getContentDescription());
        String hint = "";
        try { hint = Util.norm(n.getHintText()); } catch (Throwable ignored) { }
        boolean click = n.isClickable(), lng = n.isLongClickable(), edit = n.isEditable();
        boolean scroll = n.isScrollable();
        boolean check = n.isCheckable();
        boolean interesting = click || lng || edit || scroll || check || text.length() > 0 || desc.length() > 0;
        if (interesting) {
            me = new El();
            me.node = n;
            me.cls = cls;
            me.viewId = n.getViewIdResourceName();
            me.clickable = click;
            me.longClickable = lng;
            me.editable = edit;
            me.scrolls = scroll;
            me.enabled = n.isEnabled();
            n.getBoundsInScreen(me.bounds);
            me.parentEl = parent;
            if (check) me.checked = n.isChecked();
            me.role = roleOf(cls, click || lng, edit, scroll, check, text, desc);
            if (edit) {
                String lab = hint.length() > 0 ? hint : desc;
                if (lab.length() == 0 && me.viewId != null) lab = prettyId(me.viewId);
                me.label = lab;
                // When the field is empty, many apps report the hint as its text.
                me.value = text.equals(hint) ? "" : text;
            } else {
                me.label = desc.length() > 0 && text.length() == 0 ? desc
                        : (desc.length() > 0 && !desc.equals(text) && desc.length() < 40 ? text + " (" + desc + ")" : text);
            }
            // Tappable containers with no words of their own take their children's words.
            if (me.label.length() == 0 && (click || lng || scroll)) me.label = childText(n, 90);
            if (me.label.length() == 0 && !click && !lng && !edit && !scroll && !check) me = null;
            if (me != null && me.label.length() == 0 && (click || lng) && me.viewId != null) me.label = prettyId(me.viewId);
            if (me != null) { me.id = els.size() + 1; els.add(me); }
        }
        El next = me != null ? me : parent;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c;
            try { c = n.getChild(i); } catch (Exception e) { c = null; }
            walk(c, next, depth + 1);
        }
    }

    static String roleOf(String cls, boolean click, boolean edit, boolean scroll, boolean check, String text, String desc) {
        String c = cls.substring(cls.lastIndexOf('.') + 1);
        if (edit || c.contains("EditText")) return "input";
        if (c.contains("Switch") || c.contains("Toggle")) return "switch";
        if (check || c.contains("CheckBox") || c.contains("RadioButton")) return "checkbox";
        if (scroll || c.contains("RecyclerView") || c.contains("ListView") || c.contains("ScrollView") || c.contains("Pager")) return "list";
        if (c.contains("Tab")) return "tab";
        if (c.contains("Button")) return "button";
        if (c.contains("Image")) return click ? "button" : "image";
        if (click) return c.contains("TextView") ? "button" : "item";
        return "text";
    }

    static String prettyId(String viewId) {
        String s = viewId.substring(viewId.lastIndexOf('/') + 1).replace('_', ' ');
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    /** Joined text of a node's descendants, used as a label for rows and cards. */
    public static String childText(AccessibilityNodeInfo n, int max) {
        StringBuilder b = new StringBuilder();
        collect(n, b, max, 0);
        return b.toString().trim();
    }

    private static void collect(AccessibilityNodeInfo n, StringBuilder b, int max, int depth) {
        if (n == null || b.length() >= max || depth > 12) return;
        String t = Util.norm(n.getText());
        if (t.length() == 0) t = Util.norm(n.getContentDescription());
        if (t.length() > 0 && b.indexOf(t) < 0) {
            if (b.length() > 0) b.append(" · ");
            b.append(t);
        }
        for (int i = 0; i < n.getChildCount() && b.length() < max; i++) {
            try { collect(n.getChild(i), b, max, depth + 1); } catch (Exception ignored) { }
        }
        if (b.length() > max) b.setLength(max);
    }

    public El byId(int id) { return id >= 1 && id <= els.size() ? els.get(id - 1) : null; }

    public List<String> lines() {
        List<String> out = new ArrayList<>();
        for (El e : els) out.add(e.line());
        return out;
    }

    /** Element lines cut to a character budget, keeping the first ones (top of the screen). */
    public List<String> lines(int maxChars) {
        List<String> out = new ArrayList<>();
        int n = 0;
        for (El e : els) {
            String l = e.line();
            if (n + l.length() > maxChars) break;
            out.add(l);
            n += l.length() + 1;
        }
        return out;
    }

    /** The labels on screen, used to tell whether two screens look alike. */
    public Set<String> signature() {
        Set<String> s = new HashSet<>();
        for (El e : els) if (e.label.length() > 0 && e.label.length() < 60 && !e.label.matches(".*\\d.*")) s.add(e.label);
        return s;
    }

    public static double similarity(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) return 1;
        int inter = 0;
        for (String x : a) if (b.contains(x)) inter++;
        return inter / (double) Math.max(1, Math.min(a.size(), b.size()));
    }

    /** The smallest element under a point, preferring labelled ones. */
    public El at(int x, int y) {
        El best = null;
        long bestArea = Long.MAX_VALUE;
        for (El e : els) {
            if (!e.bounds.contains(x, y)) continue;
            long area = (long) e.bounds.width() * e.bounds.height();
            if (e.label.length() == 0) area *= 4;
            if (area < bestArea) { bestArea = area; best = e; }
        }
        return best;
    }

    /** Best match for a label (exact, then contains), optionally restricted to a role. */
    public El find(String label, String viewId) {
        if (label == null) label = "";
        String l = label.toLowerCase();
        El partial = null;
        for (El e : els) {
            String el = e.label.toLowerCase();
            boolean idOk = viewId == null || viewId.equals(e.viewId);
            if (l.length() > 0 && el.equals(l) && idOk) return e;
            if (l.length() > 0 && partial == null && idOk && (el.startsWith(l) || el.contains(l))) partial = e;
        }
        if (partial != null) return partial;
        if (viewId != null && l.length() == 0) {
            El only = null;
            for (El e : els) if (viewId.equals(e.viewId)) { if (only != null) return null; only = e; }
            return only;
        }
        return null;
    }

    public El firstEditable() {
        for (El e : els) if (e.editable && e.node.isFocused()) return e;
        for (El e : els) if (e.editable) return e;
        return null;
    }

    public El biggestList() {
        El best = null;
        long area = 0;
        for (El e : els) {
            if (!e.scrolls) continue;
            long a = (long) e.bounds.width() * e.bounds.height();
            if (a > area) { area = a; best = e; }
        }
        return best;
    }
}
