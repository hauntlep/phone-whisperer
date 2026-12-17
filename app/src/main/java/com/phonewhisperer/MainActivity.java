package com.phonewhisperer;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Locale;

/** Setup screen: turn on the service, pick a brain, download the phone model, export training data. */
public final class MainActivity extends Activity {
    private static final int PICK_MODEL = 11, PICK_TOK = 12;
    private Prefs prefs;
    private TextView serviceState, modelState, dataState, shortcutsState;
    private volatile boolean downloading;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        LinearLayout v = Ui.col(this);
        int pad = Ui.dp(this, 18);
        v.setPadding(pad, pad, pad, pad * 2);
        sv.addView(v);
        setContentView(sv);

        v.addView(Ui.title(this, "Phone Whisperer"));
        v.addView(Ui.text(this, "Tell your phone what to do in any app. It reads the screen, taps for you, and always asks before it sends, posts or deletes anything.", 14, Ui.DIM));

        // 1. Service
        card(v, "1. Turn it on");
        serviceState = Ui.text(this, "", 14, Ui.TEXT);
        v.addView(serviceState);
        v.addView(Ui.text(this, "Open Accessibility settings, tap Phone Whisperer and switch it on. On Android 13 and newer, if the switch is greyed out: open App info for Phone Whisperer, tap the ⋮ menu, choose \"Allow restricted settings\", then try again.", 13, Ui.DIM));
        LinearLayout r = Ui.row(this);
        r.addView(Ui.button(this, "Accessibility settings", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } }), Ui.weight(this, 3));
        r.addView(Ui.button(this, "App info", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        } }), Ui.weight(this, 3));
        v.addView(r);
        v.addView(Ui.text(this, "Not using it? Press and hold the ✦ bubble to hide it. Tap the accessibility button (the little person icon in your navigation bar) to bring it back and open the command bar.", 13, Ui.DIM));
        v.addView(Ui.button(this, "Show or hide the bubble", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) {
            WhisperService s = WhisperService.get();
            if (s == null) { toast("Turn Phone Whisperer on in Accessibility first."); return; }
            if (s.overlay().bubbleShown()) s.overlay().hideBubble(); else s.overlay().unhideBubble();
        } }));
        v.addView(Ui.button(this, "Allow microphone (for 🎤)", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) {
            if (Build.VERSION.SDK_INT >= 23) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        } }));

        // 2. Brain
        card(v, "2. Pick a brain");
        v.addView(Ui.text(this, "Shortcuts you teach and simple commands (open an app, flashlight, alarms) work with no AI at all. For anything else, pick one:", 13, Ui.DIM));
        RadioGroup rg = new RadioGroup(this);
        final String[][] opts = {{Prefs.BRAIN_AUTO, "Automatic: my API key if I added one, else the phone model"},
                {Prefs.BRAIN_LOCAL, "Phone model only (free, private, slower)"},
                {Prefs.BRAIN_CLOUD, "My API key only (smarter, sends screen text to that service)"},
                {Prefs.BRAIN_NONE, "No AI: shortcuts and simple commands only"}};
        for (int i = 0; i < opts.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(opts[i][1]);
            rb.setTextColor(Ui.TEXT);
            rb.setId(100 + i);
            rg.addView(rb);
            if (opts[i][0].equals(prefs.brain())) rb.setChecked(true);
        }
        rg.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() { public void onCheckedChanged(RadioGroup g, int id) {
            prefs.setBrain(opts[id - 100][0]);
        } });
        v.addView(rg);

        // 3. Phone model
        card(v, "3. Phone model");
        modelState = Ui.text(this, "", 14, Ui.TEXT);
        v.addView(modelState);
        v.addView(Ui.text(this, "Default is Qwen2.5 0.5B Instruct (about 500 MB, best on Wi-Fi). After you train your own copy in Colab, tap \"Load model files\" and pick the model.onnx and tokenizer.json it gave you.", 13, Ui.DIM));
        final EditText murl = Ui.input(this, "Model URL", prefs.modelUrl());
        final EditText turl = Ui.input(this, "Tokenizer URL", prefs.tokenizerUrl());
        v.addView(murl);
        v.addView(turl);
        r = Ui.row(this);
        r.addView(Ui.button(this, "Download", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) {
            prefs.setModelUrls(murl.getText().toString().trim(), turl.getText().toString().trim());
            download();
        } }), Ui.weight(this, 3));
        r.addView(Ui.button(this, "Load model files", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) {
            pick(PICK_MODEL);
        } }), Ui.weight(this, 3));
        v.addView(r);
        v.addView(Ui.button(this, "Test the phone model", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) { testLocal(); } }));

        // 4. API key
        card(v, "4. Your own API key (optional)");
        v.addView(Ui.text(this, "Free choices: Google Gemini (key from aistudio.google.com) or Groq (console.groq.com). Or point it at Ollama on your PC.", 13, Ui.DIM));
        final EditText kind = Ui.input(this, "Kind: openai or anthropic", prefs.cloudKind());
        final EditText base = Ui.input(this, "Base URL", prefs.cloudBase());
        final EditText model = Ui.input(this, "Model", prefs.cloudModel());
        final EditText key = Ui.input(this, "API key", prefs.cloudKey());
        key.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final CheckBox vis = new CheckBox(this);
        vis.setText("Send a screenshot too (better on apps with unlabeled buttons)");
        vis.setTextColor(Ui.TEXT);
        vis.setChecked(prefs.vision());
        LinearLayout presets = Ui.row(this);
        for (final String[] p : CloudBrain.PRESETS) {
            String shortName = p[0].split(" ")[0];
            if (p[0].startsWith("PC")) shortName = "My PC";
            presets.addView(Ui.button(this, shortName, Ui.CARD2, new View.OnClickListener() { public void onClick(View x) {
                kind.setText(p[1]); base.setText(p[2]); model.setText(p[3]);
            } }), Ui.weight(this, 2));
        }
        v.addView(presets);
        v.addView(kind); v.addView(base); v.addView(model); v.addView(key); v.addView(vis);
        r = Ui.row(this);
        r.addView(Ui.button(this, "Save", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) {
            prefs.setCloud(kind.getText().toString().trim(), base.getText().toString().trim(), model.getText().toString().trim(),
                    key.getText().toString().trim(), vis.isChecked());
            toast("Saved.");
        } }), Ui.weight(this, 3));
        r.addView(Ui.button(this, "Test", Ui.CARD2, new View.OnClickListener() { public void onClick(View x) {
            prefs.setCloud(kind.getText().toString().trim(), base.getText().toString().trim(), model.getText().toString().trim(),
                    key.getText().toString().trim(), vis.isChecked());
            testCloud();
        } }), Ui.weight(this, 3));
        v.addView(r);

        // 5. Training data
        card(v, "5. Training data");
        dataState = Ui.text(this, "", 14, Ui.TEXT);
        v.addView(dataState);
        v.addView(Ui.text(this, "Every run is saved with its steps and score. Rate runs with 👍/👎. To train: Export, put phone_whisperer_runs.jsonl in Google Drive in a folder named PhoneWhisperer, open the notebook from the GitHub repo in Colab and run round 2.", 13, Ui.DIM));
        final CheckBox logScreens = new CheckBox(this);
        logScreens.setText("Keep screen text in the log (needed for training; stays on this phone until you export)");
        logScreens.setTextColor(Ui.TEXT);
        logScreens.setChecked(prefs.logScreens());
        logScreens.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton bb, boolean on) { prefs.setLogScreens(on); } });
        v.addView(logScreens);
        v.addView(Ui.button(this, "Export to Downloads", Ui.ACCENT, new View.OnClickListener() { public void onClick(View x) {
            new Thread(new Runnable() { public void run() {
                String msg;
                try { msg = new RunLog(MainActivity.this).export(MainActivity.this); } catch (Exception e) { msg = "Export failed: " + e.getMessage(); }
                toast(msg);
            } }).start();
        } }));

        // 6. Shortcuts
        card(v, "6. Shortcuts");
        shortcutsState = Ui.text(this, "", 14, Ui.TEXT);
        v.addView(shortcutsState);

        card(v, "Try saying");
        v.addView(Ui.text(this, "• open spotify\n• flashlight on\n• set an alarm for 6:30 am\n• search lo-fi beats on youtube\n• turn on dark mode in settings\n• hide all chats I haven't opened in over a year (teach it once first)\n• draft an aesthetic post from my camera roll from this trip", 14, Ui.TEXT));
        card(v, "Safety");
        v.addView(Ui.text(this, "It never sends, posts, buys or deletes without showing you the plan and waiting for your tap. Tap the floating ✦ to start, and tap ■ any time to stop. Screen text only leaves the phone if you add an API key.", 13, Ui.DIM));
    }

    @Override protected void onResume() { super.onResume(); refresh(); }

    private void refresh() {
        boolean on = serviceOn();
        serviceState.setText(on ? "✅ On. Look for the floating ✦ bubble." : "⚪ Off.");
        serviceState.setTextColor(on ? Ui.GOOD : Ui.WARN);
        if (!downloading) modelState.setText(prefs.hasLocal()
                ? String.format(Locale.US, "✅ Ready (%d MB)", prefs.modelFile().length() >> 20) : "Not downloaded yet.");
        int[] c = new RunLog(this).counts();
        dataState.setText(c[0] + " runs, " + c[1] + " steps logged.");
        java.util.List<Shortcut> all = new Shortcuts(this).all();
        StringBuilder s = new StringBuilder(all.isEmpty() ? "None yet. Tap ✦ then Teach me." : "");
        for (Shortcut x : all) s.append("• ").append(x.name).append(" (").append(x.steps.size()).append(" steps)\n");
        shortcutsState.setText(s.toString().trim());
    }

    private boolean serviceOn() {
        String en = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (en == null) return false;
        String me = new ComponentName(this, WhisperService.class).flattenToString();
        TextUtils.SimpleStringSplitter sp = new TextUtils.SimpleStringSplitter(':');
        sp.setString(en);
        while (sp.hasNext()) if (sp.next().equalsIgnoreCase(me)) return true;
        return false;
    }

    private void card(LinearLayout v, String t) {
        TextView h = Ui.text(this, t, 17, Ui.ACCENT);
        h.setPadding(0, Ui.dp(this, 22), 0, Ui.dp(this, 6));
        v.addView(h);
    }

    private void toast(final String s) {
        runOnUiThread(new Runnable() { public void run() { android.widget.Toast.makeText(MainActivity.this, s, android.widget.Toast.LENGTH_LONG).show(); } });
    }

    private void setModelText(final String s) {
        runOnUiThread(new Runnable() { public void run() { modelState.setText(s); } });
    }

    private void download() {
        if (downloading) return;
        downloading = true;
        new Thread(new Runnable() { public void run() {
            try {
                LocalBrain.release();
                fetch(prefs.tokenizerUrl(), prefs.tokenizerFile(), "tokenizer");
                fetch(prefs.modelUrl(), prefs.modelFile(), "model");
                setModelText("✅ Downloaded. Tap Test to try it.");
            } catch (Exception e) {
                setModelText("Download stopped: " + e.getMessage() + ". Tap Download again to resume.");
            } finally {
                downloading = false;
            }
        } }).start();
    }

    private void fetch(String url, File dest, String what) throws Exception {
        File part = new File(dest.getPath() + ".part");
        for (int hop = 0; hop < 6; hop++) {
            long have = part.length();
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) { url = new URL(new URL(url), c.getHeaderField("Location")).toString(); c.disconnect(); continue; }
            if (code == 416) break; // already complete
            if (code != 200 && code != 206) throw new Exception("HTTP " + code + " for " + what);
            boolean append = code == 206;
            if (!append) have = 0;
            long total = c.getContentLengthLong();
            if (total > 0) total += have;
            InputStream in = c.getInputStream();
            OutputStream out = new FileOutputStream(part, append);
            byte[] buf = new byte[1 << 16];
            long got = have, lastShow = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                got += n;
                if (got - lastShow > (1 << 20)) {
                    lastShow = got;
                    setModelText(total > 0 ? String.format(Locale.US, "Downloading %s: %d of %d MB", what, got >> 20, total >> 20)
                            : String.format(Locale.US, "Downloading %s: %d MB", what, got >> 20));
                }
            }
            out.close(); in.close();
            break;
        }
        if (dest.exists()) dest.delete();
        if (!part.renameTo(dest)) throw new Exception("couldn't save " + what);
    }

    private void pick(int code) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        startActivityForResult(i, code);
        toast(code == PICK_MODEL ? "Pick model.onnx" : "Now pick tokenizer.json");
    }

    @Override protected void onActivityResult(final int code, int res, final Intent data) {
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        final File dest = code == PICK_MODEL ? prefs.modelFile() : prefs.tokenizerFile();
        new Thread(new Runnable() { public void run() {
            try {
                LocalBrain.release();
                File tmp = new File(dest.getPath() + ".part");
                InputStream in = getContentResolver().openInputStream(data.getData());
                OutputStream out = new FileOutputStream(tmp);
                setModelText("Copying…");
                Util.copy(in, out);
                in.close(); out.close();
                if (dest.exists()) dest.delete();
                tmp.renameTo(dest);
                setModelText("Copied " + dest.getName() + ".");
                if (code == PICK_MODEL) runOnUiThread(new Runnable() { public void run() { pick(PICK_TOK); } });
                else runOnUiThread(new Runnable() { public void run() { refresh(); } });
            } catch (Exception e) { setModelText("Couldn't copy: " + e.getMessage()); }
        } }).start();
    }

    private static final String TEST_USER = Prompt.user("turn on dark mode", "Settings", null, new java.util.ArrayList<String>(),
            java.util.Arrays.asList(Prompt.elementLine(1, "button", "Back", null, null, false, true),
                    Prompt.elementLine(2, "switch", "Dark theme", null, false, false, true),
                    Prompt.elementLine(3, "switch", "Adaptive brightness", null, true, false, true)));

    private void testLocal() {
        if (!prefs.hasLocal()) { toast("Download or load the model first."); return; }
        setModelText("Loading the model (first time takes a little while)…");
        new Thread(new Runnable() { public void run() {
            try {
                long t0 = System.currentTimeMillis();
                LocalLlm l = LocalBrain.get(prefs);
                long t1 = System.currentTimeMillis();
                String out = new LocalBrain(prefs).complete(Prompt.SYSTEM, TEST_USER, null);
                long t2 = System.currentTimeMillis();
                setModelText(String.format(Locale.US, "✅ Works. Loaded in %.1f s, answered in %.1f s:\n%s",
                        (t1 - t0) / 1000.0, (t2 - t1) / 1000.0, Util.clip(out, 160)));
            } catch (Throwable e) { setModelText("Test failed: " + e); }
        } }).start();
    }

    private void testCloud() {
        toast("Testing…");
        new Thread(new Runnable() { public void run() {
            try {
                long t0 = System.currentTimeMillis();
                String out = new CloudBrain(prefs).complete(Prompt.SYSTEM, TEST_USER, null);
                toast(String.format(Locale.US, "Works (%.1f s): %s", (System.currentTimeMillis() - t0) / 1000.0, Util.clip(out, 120)));
            } catch (Throwable e) { toast("Didn't work: " + e.getMessage()); }
        } }).start();
    }
}
