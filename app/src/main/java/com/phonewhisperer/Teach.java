package com.phonewhisperer;

import android.content.Context;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Show-me-once mode. A clear layer over the screen catches each touch, notes what was under the finger,
 * then plays the same touch into the app. Works on apps that draw their own screens too, because the
 * finger path itself is saved alongside the element it landed on.
 */
public final class Teach {
    private final WhisperService svc;
    private final Overlay ov;
    private final WindowManager wm;
    private final Context c;
    private FrameLayout layer;
    private WindowManager.LayoutParams layerLp;
    private LinearLayout bar;
    private TextView barText;
    private final List<Shortcut.Step> steps = new ArrayList<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Future<Screen> pending;
    private volatile boolean busy;
    private String what;
    private String pkg, app;
    // Typing seen through the app's own keyboard.
    private String typedText, typedLabel;
    private Shortcut.Step lastFieldTap;

    Teach(WhisperService s, Overlay o, WindowManager w, Context ctx) { svc = s; ov = o; wm = w; c = ctx; }

    void start(String what) {
        this.what = what;
        layer = new FrameLayout(c);
        layer.setBackgroundColor(0x0F7C5CFF);
        layerLp = ov.overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, Gravity.TOP | Gravity.START);
        layer.setOnTouchListener(new View.OnTouchListener() {
            final List<Float> pts = new ArrayList<>();
            long down;
            public boolean onTouch(View v, MotionEvent e) {
                if (busy) return true;
                float x = e.getRawX(), y = e.getRawY();
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        pts.clear(); pts.add(x); pts.add(y);
                        down = e.getEventTime();
                        pending = worker.submit(new java.util.concurrent.Callable<Screen>() {
                            public Screen call() { return Screen.capture(svc); }
                        });
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float lx = pts.get(pts.size() - 2), ly = pts.get(pts.size() - 1);
                        if (Math.hypot(x - lx, y - ly) > Ui.dp(c, 12)) { pts.add(x); pts.add(y); }
                        return true;
                    case MotionEvent.ACTION_UP:
                        pts.add(x); pts.add(y);
                        final float[] path = new float[pts.size()];
                        for (int i = 0; i < path.length; i++) path[i] = pts.get(i);
                        final long ms = Math.max(40, e.getEventTime() - down);
                        busy = true;
                        worker.execute(new Runnable() { public void run() { handleTouch(path, ms); } });
                        return true;
                }
                return true;
            }
        });
        try { wm.addView(layer, layerLp); } catch (Exception ignored) { }

        bar = Ui.row(c);
        bar.setBackground(Ui.round(0xF2181D26, Ui.dp(c, 16)));
        bar.setPadding(Ui.dp(c, 8), Ui.dp(c, 4), Ui.dp(c, 8), Ui.dp(c, 4));
        barText = Ui.text(c, "● Teaching: 0 steps", 13, Ui.TEXT);
        bar.addView(barText, Ui.wrap(c, 4));
        bar.addView(small("⌨ Type", new View.OnClickListener() { public void onClick(View v) { typeStep(); } }));
        bar.addView(small("Back", new View.OnClickListener() { public void onClick(View v) { globalStep("back"); } }));
        bar.addView(small("Undo", new View.OnClickListener() { public void onClick(View v) { undo(); } }));
        bar.addView(small("Done", new View.OnClickListener() { public void onClick(View v) { finish(); } }));
        bar.addView(small("✕", new View.OnClickListener() { public void onClick(View v) { cancel(); } }));
        WindowManager.LayoutParams blp = ov.overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        blp.y = Ui.dp(c, 30);
        try { wm.addView(bar, blp); } catch (Exception ignored) { }
    }

    private View small(String s, View.OnClickListener l) {
        android.widget.Button b = Ui.button(c, s, Ui.CARD2, l);
        b.setMinHeight(Ui.dp(c, 32));
        b.setMinimumHeight(Ui.dp(c, 32));
        b.setPadding(Ui.dp(c, 8), 0, Ui.dp(c, 8), 0);
        LinearLayout.LayoutParams p = Ui.wrap(c, 2);
        b.setLayoutParams(p);
        return b;
    }

    void setTouchable(boolean t) {
        if (layer == null) return;
        if (t) layerLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        else layerLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        try { wm.updateViewLayout(layer, layerLp); } catch (Exception ignored) { }
    }

    private void count() {
        Util.MAIN.post(new Runnable() { public void run() {
            if (barText != null) barText.setText("● Teaching: " + steps.size() + (steps.size() == 1 ? " step" : " steps"));
        }});
    }

    /** Keyboard typing done in the app shows up as text-changed events. */
    void onEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return;
        if (e.getPackageName() != null && svc.getPackageName().contentEquals(e.getPackageName())) return;
        AccessibilityNodeInfo n = e.getSource();
        if (n == null || !n.isEditable()) return;
        CharSequence t = n.getText();
        String hint = "";
        try { hint = Util.norm(n.getHintText()); } catch (Throwable ignored) { }
        String text = t == null ? "" : t.toString();
        if (text.equals(hint)) text = "";
        typedText = text;
        typedLabel = hint.length() > 0 ? hint : Util.norm(n.getContentDescription());
    }

    private void flushTyping() {
        if (typedText == null) return;
        Shortcut.Step s = new Shortcut.Step();
        s.kind = "type";
        s.text = typedText;
        s.label = typedLabel != null && typedLabel.length() > 0 ? typedLabel : (lastFieldTap != null ? lastFieldTap.label : "");
        if (lastFieldTap != null) { s.screen = lastFieldTap.screen; s.sig = lastFieldTap.sig; s.elId = lastFieldTap.elId; s.box = lastFieldTap.box; }
        s.pkg = pkg;
        steps.add(s);
        typedText = null;
        typedLabel = null;
        count();
    }

    private boolean onKeyboard(int x, int y) {
        try {
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                Rect r = new Rect();
                w.getBoundsInScreen(r);
                if (r.contains(x, y)) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private void handleTouch(float[] path, long ms) {
        try {
            Screen sc;
            try { sc = pending.get(); } catch (Exception e) { sc = Screen.capture(svc); }
            int x0 = Math.round(path[0]), y0 = Math.round(path[1]);
            int n = path.length;
            double moved = Math.hypot(path[n - 2] - path[0], path[n - 1] - path[1]);
            boolean swipe = moved > Ui.dp(c, 24);
            boolean keyboard = onKeyboard(x0, y0);
            if (!keyboard) {
                flushTyping();
                if (pkg == null && sc.pkg.length() > 0) { pkg = sc.pkg; app = svc.actuator().appLabel(pkg); }
                Shortcut.Step s = new Shortcut.Step();
                s.kind = swipe ? "swipe" : (ms >= 450 ? "long_press" : "tap");
                s.ms = ms;
                s.path = new float[n];
                for (int i = 0; i < n; i += 2) { s.path[i] = path[i] / sc.width; s.path[i + 1] = path[i + 1] / sc.height; }
                s.pkg = sc.pkg;
                s.screen = sc.lines(4000);
                s.sig = new ArrayList<>(sc.signature());
                Screen.El el = swipe ? null : sc.at(x0, y0);
                if (swipe) {
                    Screen.El list = null;
                    for (Screen.El e : sc.els) if (e.scrolls && e.bounds.contains(x0, y0)) list = e;
                    if (list != null) { s.label = list.label; s.elId = list.id; s.role = list.role; }
                } else if (el != null) {
                    s.label = el.label;
                    s.viewId = el.viewId;
                    s.role = el.role;
                    s.elId = el.id;
                    s.box = new float[]{el.bounds.left / (float) sc.width, el.bounds.top / (float) sc.height,
                            el.bounds.right / (float) sc.width, el.bounds.bottom / (float) sc.height};
                    s.risky = s.label.matches(Prompt.RISKY_WORDS);
                    findListItem(s, el, x0, y0);
                    if (el.editable) lastFieldTap = s; else lastFieldTap = null;
                }
                steps.add(s);
                count();
            }
            // Now let the app have the touch.
            float[] scaled = path;
            svc.actuator().path(scaled, swipe ? Math.max(200, Math.min(ms, 800)) : (ms >= 450 ? Math.max(650, ms) : 60));
            Util.sleep(keyboard ? 120 : 450);
        } catch (Throwable ignored) {
        } finally {
            busy = false;
        }
    }

    /** If the touched element sits in a scrolling list, remember the row so the step can repeat on other rows. */
    private void findListItem(Shortcut.Step s, Screen.El el, int x, int y) {
        AccessibilityNodeInfo child = el.node, parent = el.node.getParent();
        for (int i = 0; i < 12 && parent != null; i++) {
            if (parent.isScrollable() && parent.getChildCount() >= 2) {
                Rect r = new Rect();
                child.getBoundsInScreen(r);
                s.itemText = Screen.childText(child, 200);
                if (s.itemText.length() == 0) return;
                s.listViewId = parent.getViewIdResourceName();
                s.listCls = parent.getClassName() == null ? null : parent.getClassName().toString();
                s.itemOffset = new float[]{(x - r.left) / (float) Math.max(1, r.width()), (y - r.top) / (float) Math.max(1, r.height())};
                return;
            }
            child = parent;
            parent = parent.getParent();
        }
    }

    private void typeStep() {
        worker.execute(new Runnable() { public void run() {
            Util.onMainSync(new Runnable() { public void run() { setBarVisible(false); } });
            String t = ov.askText("Type the text", "It goes into the box that has the cursor", "");
            Util.onMainSync(new Runnable() { public void run() { setBarVisible(true); } });
            if (t == null || t.length() == 0) return;
            Screen sc = Screen.capture(svc);
            Screen.El f = sc.firstEditable();
            if (f == null) return;
            typedText = null;
            Shortcut.Step s = new Shortcut.Step();
            s.kind = "type";
            s.text = t;
            s.label = f.label;
            s.elId = f.id;
            s.screen = sc.lines(4000);
            s.sig = new ArrayList<>(sc.signature());
            s.pkg = sc.pkg;
            svc.actuator().type(f, t);
            steps.add(s);
            count();
        }});
    }

    private void setBarVisible(boolean v) { if (bar != null) bar.setVisibility(v ? View.VISIBLE : View.GONE); }

    private void globalStep(final String kind) {
        worker.execute(new Runnable() { public void run() {
            flushTyping();
            Screen sc = Screen.capture(svc);
            Shortcut.Step s = new Shortcut.Step();
            s.kind = kind;
            s.screen = sc.lines(4000);
            s.sig = new ArrayList<>(sc.signature());
            s.pkg = sc.pkg;
            steps.add(s);
            count();
            if ("back".equals(kind)) svc.actuator().back(); else svc.actuator().home();
        }});
    }

    private void undo() {
        worker.execute(new Runnable() { public void run() {
            if (!steps.isEmpty()) steps.remove(steps.size() - 1);
            count();
        }});
    }

    private void removeViews() {
        Util.onMainSync(new Runnable() { public void run() {
            for (View v : new View[]{layer, bar}) if (v != null) try { wm.removeView(v); } catch (Exception ignored) { }
            layer = null;
            bar = null;
        }});
    }

    void cancel() {
        removeViews();
        worker.shutdownNow();
        ov.teachEnded();
    }

    private void finish() {
        worker.execute(new Runnable() { public void run() {
            flushTyping();
            removeViews();
            ov.teachEnded();
            if (steps.isEmpty()) { ov.note("Nothing was recorded."); return; }
            Screen end = Screen.capture(svc);
            Shortcut s = new Shortcut();
            s.id = Long.toString(System.currentTimeMillis(), 36);
            s.created = System.currentTimeMillis();
            s.pkg = pkg;
            s.app = app;
            s.steps.addAll(steps);
            s.finalScreen = end.lines(4000);
            for (int i = 0; i < s.steps.size(); i++) {
                Shortcut.Step st = s.steps.get(i);
                if (st.itemText != null && ("tap".equals(st.kind) || "long_press".equals(st.kind))) { s.itemStep = i; break; }
            }
            svc.logDemo(s, what);
            String name = ov.askText("Name this shortcut", "You can run it later by saying its name", what);
            if (name == null) { ov.note("Not saved. The steps still went into your training data."); return; }
            s.name = name.trim().length() == 0 ? what : name.trim();
            svc.shortcuts().save(s);
            if (s.isList()) {
                Shortcut.Step it = s.steps.get(s.itemStep);
                int pick = ov.choose("Do the same to other rows?", "You used the row \"" + Util.clip(it.itemText, 60)
                        + "\". I can repeat your steps on other rows in that list.", "Pick rows", "Just save");
                if (pick == 0) { svc.runShortcut(s, what); return; }
            }
            ov.note("Saved \"" + s.name + "\". Say its name, or tap Shortcuts, to run it.");
            ov.showCommand();
        }});
    }
}
