package com.phonewhisperer;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Every run is saved with its prompts, actions and a score, so the model can be trained on what worked.
 * Export writes phone_whisperer_runs.jsonl to Downloads in the format train/train.py reads.
 */
public final class RunLog {
    public static final class Step {
        public String user, assistant;   // exactly what the planner saw and said (prompt format of Prompt.java)
        public boolean ok = true;
        public boolean usable = true;    // false for steps the phone model can't learn (screenshot taps)
    }

    public static final class Run {
        public String id, command, app, brain, source; // source: agent, teach, shortcut, quick
        public long time;
        public final List<Step> steps = new ArrayList<>();
        public String outcome = "running";          // done, failed, stopped, asked
        public double auto;                         // automatic score -1..1
        public int user;                            // owner's thumbs: -1, 0, 1
    }

    private final File file, ratings;

    public RunLog(Context c) {
        file = new File(c.getFilesDir(), "runs.jsonl");
        ratings = new File(c.getFilesDir(), "ratings.json");
    }

    public Run start(String command, String app, String brain, String source) {
        Run r = new Run();
        r.id = Long.toString(System.currentTimeMillis(), 36) + Integer.toString((int) (Math.random() * 1296), 36);
        r.time = System.currentTimeMillis();
        r.command = command;
        r.app = app;
        r.brain = brain;
        r.source = source;
        return r;
    }

    public synchronized void finish(Run r, String outcome, double auto) {
        r.outcome = outcome;
        r.auto = auto;
        try {
            JSONArray st = new JSONArray();
            for (Step s : r.steps) st.put(new JSONObject().put("user", s.user).put("assistant", s.assistant).put("ok", s.ok).put("usable", s.usable));
            JSONObject o = new JSONObject().put("id", r.id).put("time", r.time).put("command", r.command).put("app", r.app)
                    .put("brain", r.brain).put("source", r.source).put("outcome", outcome).put("auto", auto).put("steps", st);
            Util.appendFile(file, o.toString());
        } catch (Exception ignored) { }
    }

    public synchronized void rate(Run r, int score) {
        r.user = score;
        try {
            JSONObject o = ratings.exists() ? new JSONObject(Util.readFile(ratings)) : new JSONObject();
            o.put(r.id, score);
            Util.writeFile(ratings, o.toString());
        } catch (Exception ignored) { }
    }

    public synchronized int[] counts() {
        int runs = 0, steps = 0;
        try {
            if (!file.exists()) return new int[]{0, 0};
            BufferedReader br = new BufferedReader(new FileReader(file));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                runs++;
                steps += new JSONObject(line).getJSONArray("steps").length();
            }
            br.close();
        } catch (Exception ignored) { }
        return new int[]{runs, steps};
    }

    /** Reward for a run: the owner's thumbs if given, else the automatic score. */
    static double reward(String outcome, double auto, Integer user) {
        if (user != null && user != 0) return user;
        return auto;
    }

    /** Writes the training file to Downloads. Returns a short description of what was written. */
    public synchronized String export(Context c) throws Exception {
        Map<String, Integer> rated = new HashMap<>();
        if (ratings.exists()) {
            JSONObject o = new JSONObject(Util.readFile(ratings));
            JSONArray n = o.names();
            if (n != null) for (int i = 0; i < n.length(); i++) rated.put(n.getString(i), o.getInt(n.getString(i)));
        }
        StringBuilder out = new StringBuilder();
        int lines = 0, runs = 0;
        if (file.exists()) {
            BufferedReader br = new BufferedReader(new FileReader(file));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                JSONObject r = new JSONObject(line);
                double reward = reward(r.optString("outcome"), r.optDouble("auto", 0), rated.get(r.getString("id")));
                JSONArray st = r.getJSONArray("steps");
                boolean any = false;
                for (int i = 0; i < st.length(); i++) {
                    JSONObject s = st.getJSONObject(i);
                    if (!s.optBoolean("usable", true)) continue;
                    double rw = s.optBoolean("ok", true) ? reward : Math.min(reward, -0.5);
                    JSONArray msgs = new JSONArray()
                            .put(new JSONObject().put("role", "system").put("content", Prompt.SYSTEM))
                            .put(new JSONObject().put("role", "user").put("content", s.getString("user")))
                            .put(new JSONObject().put("role", "assistant").put("content", s.getString("assistant")));
                    out.append(new JSONObject().put("messages", msgs).put("reward", rw).put("source", r.optString("source"))
                            .put("run_id", r.getString("id")).put("step", i)).append('\n');
                    lines++;
                    any = true;
                }
                if (any) runs++;
            }
            br.close();
        }
        if (lines == 0) return "There's nothing to export yet. Run a few commands or teach a shortcut first.";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, "phone_whisperer_runs.jsonl");
        v.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
        Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IllegalStateException("Couldn't create the file in Downloads.");
        OutputStream os = c.getContentResolver().openOutputStream(uri);
        os.write(out.toString().getBytes(StandardCharsets.UTF_8));
        os.close();
        return "Saved " + lines + " training examples from " + runs + " runs to Downloads as phone_whisperer_runs.jsonl.";
    }
}
