package com.phonewhisperer;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.os.Build;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The accessibility service: owns the bubble and runs one command at a time on its own thread. */
public final class WhisperService extends AccessibilityService {
    private static volatile WhisperService instance;
    public static WhisperService get() { return instance; }

    private Prefs prefs;
    private Overlay overlay;
    private Actuator actuator;
    private RunLog runLog;
    private Shortcuts shortcuts;
    private volatile Thread running;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        prefs = new Prefs(this);
        actuator = new Actuator(this);
        runLog = new RunLog(this);
        shortcuts = new Shortcuts(this);
        overlay = new Overlay(this);
        if (!prefs.bubbleHidden()) overlay.showBubble();
        try {
            getAccessibilityButtonController().registerAccessibilityButtonCallback(
                    new android.accessibilityservice.AccessibilityButtonController.AccessibilityButtonCallback() {
                        @Override public void onClicked(android.accessibilityservice.AccessibilityButtonController c) { onAccessibilityButton(); }
                    });
        } catch (Throwable ignored) { }
        instance = this;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        Overlay o = overlay;
        if (o != null && o.teaching()) { Teach t = o.teach(); if (t != null) t.onEvent(e); }
    }

    @Override public void onInterrupt() { stopRun(); }

    @Override public void onDestroy() {
        instance = null;
        stopRun();
        if (overlay != null) overlay.destroy();
        LocalBrain.release();
        super.onDestroy();
    }

    public Prefs prefs() { return prefs; }
    public Overlay overlay() { return overlay; }
    public Actuator actuator() { return actuator; }
    public RunLog runLog() { return runLog; }
    public Shortcuts shortcuts() { return shortcuts; }
    public boolean busy() { return running != null; }

    /** Which brain plans free-form commands right now, or null if none is set up. */
    public Brain brain() {
        String b = prefs.brain();
        if (Prefs.BRAIN_NONE.equals(b)) return null;
        if (Prefs.BRAIN_CLOUD.equals(b)) return prefs.hasCloud() ? new CloudBrain(prefs) : null;
        if (Prefs.BRAIN_LOCAL.equals(b)) return prefs.hasLocal() ? new LocalBrain(prefs) : null;
        if (prefs.hasCloud()) return new CloudBrain(prefs);
        if (prefs.hasLocal()) return new LocalBrain(prefs);
        return null;
    }

    public String brainLabel() {
        Brain b = brain();
        return b == null ? "No AI set up: shortcuts and simple commands only" : "Brain: " + b.name();
    }

    /** The system accessibility button (or shortcut): brings a hidden bubble back and opens the command bar. */
    public void onAccessibilityButton() {
        if (running != null) { onBubbleTap(); return; }
        if (!overlay.bubbleShown()) overlay.unhideBubble();
        overlay.showCommand();
    }

    public void onBubbleTap() {
        if (running != null) { stopRun(); overlay.note("Stopped."); overlay.showCommand(); return; }
        if (overlay.panelShown()) overlay.hidePanel(); else overlay.showCommand();
    }

    private void start(final String what, final Runnable job) {
        if (running != null) { overlay.note("Still busy. Tap the bubble to stop the current task first."); return; }
        Thread t = new Thread(new Runnable() { public void run() {
            overlay.bubbleState("run");
            try { job.run(); }
            catch (Util.Stopped s) { overlay.note("Stopped."); }
            catch (Throwable e) { overlay.note("Something went wrong: " + Util.clip(String.valueOf(e.getMessage()), 160)); }
            finally {
                running = null;
                overlay.status(null);
                overlay.bubbleState("idle");
            }
        } }, "whisper-run");
        running = t;
        t.start();
    }

    public void stopRun() {
        Thread t = running;
        if (t == null) return;
        overlay.cancelWaiting();
        LocalBrain.cancel();
        t.interrupt();
    }

    public void runCommand(final String command) {
        final String cmd = command == null ? "" : command.trim();
        if (cmd.length() == 0) return;
        overlay.hidePanel();
        start(cmd, new Runnable() { public void run() {
            Shortcut sc = shortcuts.best(cmd, 0.8);
            if (sc != null) { new Replayer(WhisperService.this).run(sc, cmd); return; }
            String quick = new QuickCommands(WhisperService.this).handle(cmd);
            if (quick != null) {
                RunLog.Run r = runLog.start(cmd, null, "none", "quick");
                runLog.finish(r, "done", 0);
                overlay.note(quick);
                return;
            }
            Brain b = brain();
            if (b == null) {
                overlay.note("I need a brain for that one. Open Phone Whisperer to download the phone model or add a free API key. Or tap Teach me and show me once.");
                overlay.showCommand();
                return;
            }
            Shortcut example = shortcuts.best(cmd, 0.35);
            new Agent(WhisperService.this, b).run(cmd, example);
        } });
    }

    public void runShortcut(final Shortcut s, final String command) {
        start(s.name, new Runnable() { public void run() {
            new Replayer(WhisperService.this).run(s, command != null ? command : s.name);
        } });
    }

    /** Turns a demonstration into gold training examples (every step the owner did, then done). */
    public void logDemo(Shortcut s, String what) {
        try {
            RunLog.Run run = runLog.start(what, s.app, "owner", "teach");
            List<String> hist = new ArrayList<>();
            int n = 1;
            for (Shortcut.Step st : s.steps) {
                if (st.screen == null || st.screen.isEmpty()) { hist.add(st.promptLine(n++)); continue; }
                RunLog.Step l = new RunLog.Step();
                l.user = Prompt.user(what, s.app, null, hist, st.screen);
                String k = st.kind;
                if ("back".equals(k) || "home".equals(k)) l.assistant = Prompt.action(k, -1, null, null, null, null, null, false);
                else if (("tap".equals(k) || "long_press".equals(k)) && st.elId >= 0) l.assistant = Prompt.action(k, st.elId, null, null, null, null, null, st.risky);
                else if ("type".equals(k) && st.elId >= 0) l.assistant = Prompt.action("type", st.elId, st.text, null, null, null, null, false);
                else if ("swipe".equals(k)) l.assistant = Prompt.action("scroll", -1, null, st.promptLine(1).contains("down") ? "down" : "up", null, null, null, false);
                else { l.assistant = "{}"; l.usable = false; }
                run.steps.add(l);
                hist.add(st.promptLine(n++));
            }
            if (s.finalScreen != null && !s.finalScreen.isEmpty()) {
                RunLog.Step l = new RunLog.Step();
                l.user = Prompt.user(what, s.app, null, hist, s.finalScreen);
                l.assistant = Prompt.action("done", -1, null, null, null, null, Prompt.clean(what, 80), false);
                run.steps.add(l);
            }
            runLog.finish(run, "done", 1.0);
        } catch (Exception ignored) { }
    }

    /** A screenshot for brains that can see (Android 11+), or null. */
    public Bitmap screenshot() {
        if (Build.VERSION.SDK_INT < 30) return null;
        final Bitmap[] out = new Bitmap[1];
        final CountDownLatch l = new CountDownLatch(1);
        overlay.setPassThrough(true);
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult r) {
                    try {
                        Bitmap hw = Bitmap.wrapHardwareBuffer(r.getHardwareBuffer(), r.getColorSpace());
                        if (hw != null) out[0] = hw.copy(Bitmap.Config.ARGB_8888, false);
                        r.getHardwareBuffer().close();
                    } catch (Throwable ignored) { }
                    l.countDown();
                }
                @Override public void onFailure(int code) { l.countDown(); }
            });
            l.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new Util.Stopped();
        } finally {
            overlay.setPassThrough(false);
        }
        return out[0];
    }
}
