package com.phonewhisperer;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Everything drawn over other apps: the bubble, the command panel (kept at the top so the keyboard never hides it),
 * the status line during a run, and the teach-mode layer. Public methods are safe to call from any thread.
 */
public final class Overlay {
    private final WhisperService svc;
    private final WindowManager wm;
    private final Context c;
    private TextView bubble;
    private WindowManager.LayoutParams bubbleLp;
    private LinearLayout panel;
    private WindowManager.LayoutParams panelLp;
    private TextView status;
    private WindowManager.LayoutParams statusLp;
    private boolean panelShown, statusShown, passThrough;
    private EditText cmdInput;
    private TextView lastMsg;
    private String lastText = "";
    private SpeechRecognizer speech;
    private Teach teach;
    private Waiter waiter;

    public Overlay(WhisperService s) {
        svc = s;
        c = s;
        wm = (WindowManager) s.getSystemService(Context.WINDOW_SERVICE);
    }

    private WindowManager.LayoutParams lp(int w, int h, int flags, int gravity) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        p.gravity = gravity;
        return p;
    }

    // ---------------------------------------------------------------- bubble

    public void showBubble() {
        Util.MAIN.post(new Runnable() { public void run() {
            if (bubble != null) return;
            bubble = new TextView(c);
            bubble.setText("✦");
            bubble.setTextSize(22);
            bubble.setTextColor(Color.WHITE);
            bubble.setGravity(Gravity.CENTER);
            setBubbleColor(Ui.ACCENT);
            int s = Ui.dp(c, 48);
            bubbleLp = lp(s, s, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    Gravity.TOP | Gravity.END);
            bubbleLp.y = svc.prefs().bubbleY();
            bubble.setOnTouchListener(new View.OnTouchListener() {
                float downY; int startY; boolean moved; long downAt;
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN: downY = e.getRawY(); startY = bubbleLp.y; moved = false; downAt = e.getEventTime(); return true;
                        case MotionEvent.ACTION_MOVE:
                            int dy = Math.round(e.getRawY() - downY);
                            if (Math.abs(dy) > Ui.dp(c, 6)) moved = true;
                            if (moved) { bubbleLp.y = Math.max(0, startY + dy); try { wm.updateViewLayout(bubble, bubbleLp); } catch (Exception ignored) { } }
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (moved) svc.prefs().setBubbleY(bubbleLp.y);
                            else if (e.getEventTime() - downAt > 600 && !svc.busy() && !teaching()) hideBubble();
                            else svc.onBubbleTap();
                            return true;
                    }
                    return false;
                }
            });
            try { wm.addView(bubble, bubbleLp); } catch (Exception ignored) { bubble = null; }
        }});
    }

    /** Hides the bubble until the accessibility button or the app brings it back. */
    public void hideBubble() {
        svc.prefs().setBubbleHidden(true);
        Util.MAIN.post(new Runnable() { public void run() {
            if (bubble != null) { try { wm.removeView(bubble); } catch (Exception ignored) { } bubble = null; }
        }});
        hidePanel();
        status("Bubble hidden. Tap the accessibility button to bring it back.");
        Util.MAIN.postDelayed(new Runnable() { public void run() { status(null); } }, 3500);
    }

    public void unhideBubble() {
        svc.prefs().setBubbleHidden(false);
        showBubble();
    }

    public boolean bubbleShown() { return bubble != null; }

    private void setBubbleColor(int color) {
        if (bubble != null) bubble.setBackground(Ui.round(color, Ui.dp(c, 24)));
    }

    public void bubbleState(final String state) {
        Util.MAIN.post(new Runnable() { public void run() {
            setBubbleColor("run".equals(state) ? Ui.WARN : "teach".equals(state) ? Ui.BAD : Ui.ACCENT);
            if (bubble != null) bubble.setText("run".equals(state) ? "■" : "teach".equals(state) ? "●" : "✦");
        }});
    }

    /** While a gesture plays, our windows must not catch it. */
    public void setPassThrough(final boolean on) {
        Util.onMainSync(new Runnable() { public void run() {
            passThrough = on;
            touchable(bubble, bubbleLp, !on);
            if (panelShown) touchable(panel, panelLp, !on);
            if (teach != null) teach.setTouchable(!on);
        }});
    }

    private void touchable(View v, WindowManager.LayoutParams p, boolean t) {
        if (v == null || p == null) return;
        if (t) p.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        else p.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        try { wm.updateViewLayout(v, p); } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- status line

    public void status(final String s) {
        Util.MAIN.post(new Runnable() { public void run() {
            if (status == null) {
                status = Ui.text(c, "", 13, Ui.TEXT);
                status.setBackground(Ui.round(0xE6181D26, Ui.dp(c, 14)));
                status.setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
                status.setMaxLines(2);
                statusLp = lp(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                        Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                statusLp.y = Ui.dp(c, 36);
            }
            if (s == null) {
                if (statusShown) { try { wm.removeView(status); } catch (Exception ignored) { } statusShown = false; }
                return;
            }
            status.setText(s);
            if (!statusShown) { try { wm.addView(status, statusLp); statusShown = true; } catch (Exception ignored) { } }
        }});
    }

    // ---------------------------------------------------------------- panel

    private void ensurePanel() {
        if (panel != null) return;
        panel = Ui.col(c);
        panel.setBackground(Ui.round(Ui.CARD, Ui.dp(c, 18)));
        int p = Ui.dp(c, 12);
        panel.setPadding(p, p, p, p);
        panelLp = lp(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                Gravity.TOP);
        panelLp.y = Ui.dp(c, 28);
        panelLp.horizontalMargin = 0.02f;
        panelLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE;
        panel.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE && waiter == null) hidePanel();
                return false;
            }
        });
    }

    private void showPanelView(final View content, final boolean wantsKeyboard) {
        ensurePanel();
        panel.removeAllViews();
        panel.addView(content, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        if (wantsKeyboard) panelLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        else panelLp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        try {
            if (panelShown) wm.updateViewLayout(panel, panelLp);
            else { wm.addView(panel, panelLp); panelShown = true; }
        } catch (Exception ignored) { }
    }

    public void hidePanel() {
        Util.MAIN.post(new Runnable() { public void run() {
            stopListening();
            if (panelShown) {
                hideKeyboard();
                try { wm.removeView(panel); } catch (Exception ignored) { }
                panelShown = false;
            }
        }});
    }

    public boolean panelShown() { return panelShown; }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) c.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && panel != null) imm.hideSoftInputFromWindow(panel.getWindowToken(), 0);
    }

    /** The main command panel. */
    public void showCommand() {
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            LinearLayout head = Ui.row(c);
            TextView t = Ui.title(c, "Phone Whisperer");
            head.addView(t, Ui.weight(c, 2));
            head.addView(Ui.text(c, svc.brainLabel(), 12, Ui.DIM), Ui.wrap(c, 2));
            v.addView(head);
            LinearLayout r = Ui.row(c);
            cmdInput = Ui.input(c, "Tell me what to do…", "");
            cmdInput.setSingleLine(false);
            cmdInput.setMaxLines(3);
            cmdInput.setImeOptions(EditorInfo.IME_ACTION_GO);
            cmdInput.setRawInputType(EditorInfo.TYPE_CLASS_TEXT | EditorInfo.TYPE_TEXT_FLAG_CAP_SENTENCES);
            cmdInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
                public boolean onEditorAction(TextView tv, int id, KeyEvent ev) { submit(); return true; }
            });
            r.addView(cmdInput, Ui.weight(c, 2));
            r.addView(Ui.button(c, "🎤", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { listen(); } }), Ui.wrap(c, 2));
            r.addView(Ui.button(c, "Go", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) { submit(); } }), Ui.wrap(c, 2));
            v.addView(r);
            LinearLayout r2 = Ui.row(c);
            r2.addView(Ui.button(c, "Teach me", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { askTeach(); } }), Ui.weight(c, 2));
            r2.addView(Ui.button(c, "Shortcuts", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { showShortcuts(); } }), Ui.weight(c, 2));
            r2.addView(Ui.button(c, "Close", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { hidePanel(); } }), Ui.weight(c, 2));
            v.addView(r2);
            lastMsg = Ui.text(c, lastText, 13, Ui.DIM);
            lastMsg.setPadding(Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4), 0);
            lastMsg.setMaxLines(6);
            if (lastText.length() > 0) v.addView(lastMsg);
            showPanelView(v, true);
            cmdInput.requestFocus();
            Util.MAIN.postDelayed(new Runnable() { public void run() {
                InputMethodManager imm = (InputMethodManager) c.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && cmdInput != null) imm.showSoftInput(cmdInput, 0);
            }}, 150);
        }});
    }

    private void submit() {
        if (cmdInput == null) return;
        final String cmd = cmdInput.getText().toString().trim();
        if (cmd.length() == 0) return;
        hidePanel();
        svc.runCommand(cmd);
    }

    /** Shows a short result note under the command box next time it opens. */
    public void note(String s) { lastText = s == null ? "" : s; }

    // ---------------------------------------------------------------- voice

    private void listen() {
        if (!SpeechRecognizer.isRecognitionAvailable(c)) { toastInPanel("Speech recognition isn't available on this phone."); return; }
        if (c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            toastInPanel("Open the Phone Whisperer app once and allow the microphone, then try again.");
            return;
        }
        stopListening();
        speech = SpeechRecognizer.createSpeechRecognizer(c);
        speech.setRecognitionListener(new RecognitionListener() {
            public void onReadyForSpeech(Bundle b) { if (cmdInput != null) cmdInput.setHint("Listening…"); }
            public void onBeginningOfSpeech() { }
            public void onRmsChanged(float v) { }
            public void onBufferReceived(byte[] b) { }
            public void onEndOfSpeech() { }
            public void onError(int e) { if (cmdInput != null) cmdInput.setHint("Didn't catch that. Tap 🎤 to try again."); }
            public void onResults(Bundle b) {
                ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (r != null && !r.isEmpty() && cmdInput != null) { cmdInput.setText(r.get(0)); submit(); }
            }
            public void onPartialResults(Bundle b) {
                ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (r != null && !r.isEmpty() && cmdInput != null) cmdInput.setText(r.get(0));
            }
            public void onEvent(int t, Bundle b) { }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        speech.startListening(i);
    }

    private void stopListening() {
        if (speech != null) { try { speech.destroy(); } catch (Exception ignored) { } speech = null; }
    }

    private void toastInPanel(String s) {
        lastText = s;
        if (lastMsg != null) { lastMsg.setText(s); if (lastMsg.getParent() == null && panel != null && panel.getChildCount() > 0) ((LinearLayout) panel.getChildAt(0)).addView(lastMsg); }
    }

    // ---------------------------------------------------------------- blocking questions (call from the worker thread)

    private static final class Waiter {
        final CountDownLatch latch = new CountDownLatch(1);
        Object result;
        void done(Object r) { result = r; latch.countDown(); }
    }

    private Object await(Waiter w) {
        waiter = w;
        try { w.latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Util.Stopped(); }
        finally { waiter = null; hidePanel(); }
        return w.result;
    }

    /** Cancels whatever question is open (used by Stop). */
    public void cancelWaiting() { Waiter w = waiter; if (w != null) w.done(null); }

    /** Shows a plan and waits for the owner's tap. Returns true only on the yes button. */
    public boolean confirm(final String title, final List<String> lines, final String yes) {
        final Waiter w = new Waiter();
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            v.addView(Ui.title(c, title));
            StringBuilder b = new StringBuilder();
            for (String l : lines) b.append("• ").append(l).append('\n');
            TextView body = Ui.text(c, b.toString().trim(), 14, Ui.TEXT);
            ScrollView sv = new ScrollView(c);
            sv.addView(body);
            v.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.min(Ui.dp(c, 300), Ui.dp(c, 24) * (lines.size() + 1))));
            LinearLayout r = Ui.row(c);
            r.addView(Ui.button(c, yes, Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) { w.done(Boolean.TRUE); } }), Ui.weight(c, 3));
            r.addView(Ui.button(c, "Stop", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { w.done(Boolean.FALSE); } }), Ui.weight(c, 3));
            v.addView(r);
            showPanelView(v, false);
        }});
        return Boolean.TRUE.equals(await(w));
    }

    /** Two-choice question; returns 0 for the first, 1 for the second, -1 for stop. */
    public int choose(final String title, final String body, final String a, final String b) {
        final Waiter w = new Waiter();
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            v.addView(Ui.title(c, title));
            if (body != null) v.addView(Ui.text(c, body, 14, Ui.TEXT));
            LinearLayout r = Ui.row(c);
            r.addView(Ui.button(c, a, Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) { w.done(0); } }), Ui.weight(c, 3));
            r.addView(Ui.button(c, b, Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { w.done(1); } }), Ui.weight(c, 3));
            r.addView(Ui.button(c, "Stop", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { w.done(-1); } }), Ui.weight(c, 3));
            v.addView(r);
            showPanelView(v, false);
        }});
        Object o = await(w);
        return o == null ? -1 : (Integer) o;
    }

    /** Asks for typed text; returns null if cancelled. */
    public String askText(final String title, final String hint, final String value) {
        final Waiter w = new Waiter();
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            v.addView(Ui.title(c, title));
            final EditText e = Ui.input(c, hint, value == null ? "" : value);
            v.addView(e, Ui.fill(c, 4));
            LinearLayout r = Ui.row(c);
            r.addView(Ui.button(c, "OK", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) { w.done(e.getText().toString()); } }), Ui.weight(c, 3));
            r.addView(Ui.button(c, "Cancel", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { w.done(null); } }), Ui.weight(c, 3));
            v.addView(r);
            showPanelView(v, true);
            e.requestFocus();
        }});
        return (String) await(w);
    }

    /** Lets the owner tick which list items to act on. Returns the chosen indexes, or null if stopped. */
    @SuppressWarnings("unchecked")
    public List<Integer> chooseItems(final String title, final List<String> items, final boolean[] preselected,
                                     final ItemFilter filter) {
        final Waiter w = new Waiter();
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            v.addView(Ui.title(c, title));
            final List<CheckBox> boxes = new ArrayList<>();
            final TextView count = Ui.text(c, "", 13, Ui.DIM);
            final Runnable recount = new Runnable() { public void run() {
                int n = 0;
                for (CheckBox b : boxes) if (b.isChecked()) n++;
                count.setText(n + " of " + boxes.size() + " picked");
            }};
            LinearLayout chips = Ui.row(c);
            for (final String[] f : new String[][]{{"All", "all"}, {"None", "none"}, {"Older than 1 year", "age365"}, {"Older than 30 days", "age30"}}) {
                chips.addView(Ui.button(c, f[0], Ui.CARD2, new View.OnClickListener() { public void onClick(View x) {
                    boolean[] sel = filter.apply(f[1], items);
                    for (int i = 0; i < boxes.size(); i++) boxes.get(i).setChecked(sel[i]);
                    recount.run();
                }}), Ui.wrap(c, 2));
            }
            android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(c);
            hs.addView(chips);
            v.addView(hs);
            LinearLayout list = Ui.col(c);
            for (int i = 0; i < items.size(); i++) {
                CheckBox cb = new CheckBox(c);
                cb.setText(Util.clip(items.get(i), 90));
                cb.setTextColor(Ui.TEXT);
                cb.setChecked(preselected != null && preselected[i]);
                cb.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(android.widget.CompoundButton b, boolean x) { recount.run(); }
                });
                boxes.add(cb);
                list.addView(cb);
            }
            ScrollView sv = new ScrollView(c);
            sv.addView(list);
            v.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(c, 300)));
            v.addView(count);
            recount.run();
            LinearLayout r = Ui.row(c);
            r.addView(Ui.button(c, "Next", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) {
                List<Integer> out = new ArrayList<>();
                for (int i = 0; i < boxes.size(); i++) if (boxes.get(i).isChecked()) out.add(i);
                w.done(out);
            }}), Ui.weight(c, 3));
            r.addView(Ui.button(c, "Stop", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { w.done(null); } }), Ui.weight(c, 3));
            v.addView(r);
            showPanelView(v, false);
        }});
        return (List<Integer>) await(w);
    }

    public interface ItemFilter { boolean[] apply(String kind, List<String> items); }

    /** Thumbs up/down after a run. Doesn't block; the answer goes to the run log. */
    public void rate(final String summary, final RunLog.Run run) {
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            v.addView(Ui.title(c, "How did I do?"));
            v.addView(Ui.text(c, summary, 14, Ui.TEXT));
            LinearLayout r = Ui.row(c);
            r.addView(Ui.button(c, "👍 Good", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { svc.runLog().rate(run, 1); note(summary + " (rated 👍)"); hidePanel(); } }), Ui.weight(c, 3));
            r.addView(Ui.button(c, "👎 Bad", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { svc.runLog().rate(run, -1); note(summary + " (rated 👎)"); hidePanel(); } }), Ui.weight(c, 3));
            r.addView(Ui.button(c, "Close", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { hidePanel(); } }), Ui.weight(c, 3));
            v.addView(r);
            showPanelView(v, false);
        }});
    }

    // ---------------------------------------------------------------- shortcuts list

    public void showShortcuts() {
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            v.addView(Ui.title(c, "Shortcuts"));
            List<Shortcut> all = svc.shortcuts().all();
            if (all.isEmpty()) v.addView(Ui.text(c, "Nothing saved yet. Tap Teach me and show me a task once.", 14, Ui.DIM));
            LinearLayout list = Ui.col(c);
            for (final Shortcut s : all) {
                LinearLayout r = Ui.row(c);
                LinearLayout txt = Ui.col(c);
                TextView name = Ui.text(c, s.name, 15, Ui.TEXT);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                txt.addView(name);
                txt.addView(Ui.text(c, s.summary(), 12, Ui.DIM));
                r.addView(txt, Ui.weight(c, 2));
                r.addView(Ui.button(c, "Run", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) { hidePanel(); svc.runShortcut(s, null); } }), Ui.wrap(c, 2));
                r.addView(Ui.button(c, "🗑", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { svc.shortcuts().delete(s); showShortcuts(); } }), Ui.wrap(c, 2));
                list.addView(r);
            }
            ScrollView sv = new ScrollView(c);
            sv.addView(list);
            v.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.min(Ui.dp(c, 360), Ui.dp(c, 64) * Math.max(1, all.size()))));
            v.addView(Ui.button(c, "Back", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { showCommand(); } }), Ui.fill(c, 2));
            showPanelView(v, false);
        }});
    }

    // ---------------------------------------------------------------- teach mode

    private void askTeach() {
        Util.MAIN.post(new Runnable() { public void run() {
            LinearLayout v = Ui.col(c);
            v.addView(Ui.title(c, "Show me once"));
            v.addView(Ui.text(c, "Say what you're about to do, then do it one time. I'll copy your taps and learn the steps. "
                    + "Each tap goes through a moment after you lift your finger.", 13, Ui.DIM));
            final EditText e = Ui.input(c, "e.g. hide a chat I haven't opened in a year", "");
            v.addView(e, Ui.fill(c, 4));
            LinearLayout r = Ui.row(c);
            r.addView(Ui.button(c, "Start", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) {
                String what = e.getText().toString().trim();
                hidePanel();
                startTeach(what.length() == 0 ? "My shortcut" : what);
            }}), Ui.weight(c, 3));
            r.addView(Ui.button(c, "Cancel", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { showCommand(); } }), Ui.weight(c, 3));
            v.addView(r);
            showPanelView(v, true);
            e.requestFocus();
        }});
    }

    public void startTeach(String what) {
        Util.MAIN.postDelayed(new Runnable() { public void run() {
            teach = new Teach(svc, Overlay.this, wm, c);
            teach.start(what);
            bubbleState("teach");
        }}, 400);
    }

    public void teachEnded() { teach = null; bubbleState("idle"); }
    public boolean teaching() { return teach != null; }
    public Teach teach() { return teach; }

    public WindowManager.LayoutParams overlayParams(int w, int h, int flags, int gravity) { return lp(w, h, flags, gravity); }

    public void destroy() {
        Util.MAIN.post(new Runnable() { public void run() {
            stopListening();
            if (teach != null) teach.cancel();
            for (View v : new View[]{bubble, panelShown ? panel : null, statusShown ? status : null}) {
                if (v != null) try { wm.removeView(v); } catch (Exception ignored) { }
            }
            bubble = null; panelShown = false; statusShown = false;
        }});
    }

    static FrameLayout.LayoutParams frame(int w, int h, int g) { return new FrameLayout.LayoutParams(w, h, g); }
}
