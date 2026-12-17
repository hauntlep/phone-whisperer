package com.phonewhisperer;

import android.content.Context;

import org.json.JSONArray;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Saved shortcuts, kept in one JSON file in the app's private storage. */
public final class Shortcuts {
    private final File file;
    private final List<Shortcut> list = new ArrayList<>();

    public Shortcuts(Context c) {
        file = new File(c.getFilesDir(), "shortcuts.json");
        try {
            if (file.exists()) {
                JSONArray a = new JSONArray(Util.readFile(file));
                for (int i = 0; i < a.length(); i++) list.add(Shortcut.fromJson(a.getJSONObject(i)));
            }
        } catch (Exception ignored) { }
    }

    public synchronized List<Shortcut> all() { return new ArrayList<>(list); }

    public synchronized void save(Shortcut s) {
        for (int i = 0; i < list.size(); i++) if (list.get(i).id.equals(s.id)) { list.set(i, s); write(); return; }
        list.add(0, s);
        write();
    }

    public synchronized void delete(Shortcut s) {
        for (int i = 0; i < list.size(); i++) if (list.get(i).id.equals(s.id)) { list.remove(i); break; }
        write();
    }

    public synchronized Shortcut best(String command, double min) {
        Shortcut best = null;
        double score = min;
        for (Shortcut s : list) {
            double m = s.match(command);
            if (m >= score) { score = m; best = s; }
        }
        return best;
    }

    private void write() {
        try {
            JSONArray a = new JSONArray();
            for (Shortcut s : list) a.put(s.toJson());
            Util.writeFile(file, a.toString());
        } catch (Exception ignored) { }
    }
}
