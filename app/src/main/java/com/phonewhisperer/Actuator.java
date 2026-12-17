package com.phonewhisperer;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Path;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Does the taps, typing, scrolling and swipes. Call from a worker thread, never the main one. */
public final class Actuator {
    private final WhisperService svc;

    public Actuator(WhisperService s) { svc = s; }

    public boolean tap(Screen.El e) {
        AccessibilityNodeInfo n = e.node;
        for (int i = 0; i < 6 && n != null; i++) {
            if (n.isClickable() && n.isEnabled()) {
                if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                break;
            }
            n = n.getParent();
        }
        return tapXY(e.cx(), e.cy());
    }

    public boolean longPress(Screen.El e) {
        AccessibilityNodeInfo n = e.node;
        for (int i = 0; i < 6 && n != null; i++) {
            if (n.isLongClickable()) {
                if (n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true;
                break;
            }
            n = n.getParent();
        }
        return press(e.cx(), e.cy(), 800);
    }

    public boolean type(Screen.El e, String text) {
        AccessibilityNodeInfo n = e.node;
        if (!n.isEditable()) {
            AccessibilityNodeInfo f = findEditable(n, 0);
            if (f != null) n = f;
        }
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        if (!n.isFocused()) n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    /** Presses the keyboard's Enter or Search key on the focused field. */
    public boolean enter() {
        AccessibilityNodeInfo f = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null) return false;
        try {
            return f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        } catch (Throwable t) { return false; }
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo n, int d) {
        if (n == null || d > 6) return null;
        if (n.isEditable()) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findEditable(n.getChild(i), d + 1);
            if (r != null) return r;
        }
        return null;
    }

    public boolean scroll(Screen.El e, boolean down, Screen sc) {
        AccessibilityNodeInfo n = e != null ? e.node : null;
        for (int i = 0; i < 6 && n != null; i++) {
            if (n.isScrollable()) {
                if (n.performAction(down ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true;
                break;
            }
            n = n.getParent();
        }
        int x = e != null ? e.cx() : sc.width / 2;
        int top = e != null ? e.bounds.top : sc.height / 5, bot = e != null ? e.bounds.bottom : sc.height * 4 / 5;
        int y1 = top + (bot - top) * 3 / 4, y2 = top + (bot - top) / 4;
        return down ? swipe(x, y1, x, y2, 350) : swipe(x, y2, x, y1, 350);
    }

    public boolean tapXY(int x, int y) { return press(x, y, 60); }

    public boolean press(int x, int y, long ms) {
        Path p = new Path();
        p.moveTo(Math.max(1, x), Math.max(1, y));
        return gesture(new GestureDescription.StrokeDescription(p, 0, Math.max(1, ms)));
    }

    public boolean swipe(int x1, int y1, int x2, int y2, long ms) {
        Path p = new Path();
        p.moveTo(Math.max(1, x1), Math.max(1, y1));
        p.lineTo(Math.max(1, x2), Math.max(1, y2));
        return gesture(new GestureDescription.StrokeDescription(p, 0, Math.max(10, ms)));
    }

    /** Replays a recorded finger path (points as x,y pairs, evenly spread over ms). */
    public boolean path(float[] xy, long ms) {
        if (xy.length < 4) return press((int) xy[0], (int) xy[1], ms);
        Path p = new Path();
        p.moveTo(Math.max(1, xy[0]), Math.max(1, xy[1]));
        for (int i = 2; i + 1 < xy.length; i += 2) p.lineTo(Math.max(1, xy[i]), Math.max(1, xy[i + 1]));
        return gesture(new GestureDescription.StrokeDescription(p, 0, Math.max(10, ms)));
    }

    private boolean gesture(GestureDescription.StrokeDescription s) {
        svc.overlay().setPassThrough(true);
        try {
            final boolean[] ok = {false};
            final CountDownLatch l = new CountDownLatch(1);
            GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
            boolean sent = svc.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
                @Override public void onCompleted(GestureDescription d) { ok[0] = true; l.countDown(); }
                @Override public void onCancelled(GestureDescription d) { l.countDown(); }
            }, null);
            if (!sent) return false;
            try { l.await(s.getDuration() + 3000, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { throw new Util.Stopped(); }
            return ok[0];
        } finally {
            svc.overlay().setPassThrough(false);
        }
    }

    public boolean back() { return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); }
    public boolean home() { return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); }
    public boolean recents() { return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); }
    public boolean notifications() { return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS); }
    public boolean quickSettings() { return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS); }
    public boolean screenshot() { return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT); }
    public boolean lock() { return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN); }

    /** Opens the installed app whose name best matches; returns its name or null. */
    public String openApp(String name) {
        PackageManager pm = svc.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
        String want = name.toLowerCase().replaceAll("[^a-z0-9 ]", "").trim();
        if (want.length() == 0) return null;
        ResolveInfo best = null;
        int bestScore = 0;
        for (ResolveInfo ri : apps) {
            String label = String.valueOf(ri.loadLabel(pm)).toLowerCase().replaceAll("[^a-z0-9 ]", "").trim();
            int score = 0;
            if (label.equals(want)) score = 100;
            else if (label.startsWith(want) || want.startsWith(label)) score = 60;
            else if (label.contains(want) || want.contains(label)) score = 40;
            else if (ri.activityInfo.packageName.toLowerCase().contains(want.replace(" ", ""))) score = 30;
            if (score > bestScore) { bestScore = score; best = ri; }
        }
        if (best == null) return null;
        Intent i = pm.getLaunchIntentForPackage(best.activityInfo.packageName);
        if (i == null) return null;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        svc.startActivity(i);
        return String.valueOf(best.loadLabel(pm));
    }

    public String appLabel(String pkg) {
        try {
            PackageManager pm = svc.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception e) { return pkg; }
    }
}
