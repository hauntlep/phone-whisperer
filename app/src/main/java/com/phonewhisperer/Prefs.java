package com.phonewhisperer;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/** All settings in one place. */
public final class Prefs {
    public static final String BRAIN_AUTO = "auto", BRAIN_LOCAL = "local", BRAIN_CLOUD = "cloud", BRAIN_NONE = "none";

    private final SharedPreferences p;
    private final Context ctx;

    public Prefs(Context c) {
        ctx = c.getApplicationContext();
        p = ctx.getSharedPreferences("pw", Context.MODE_PRIVATE);
    }

    public String brain() { return p.getString("brain", BRAIN_AUTO); }
    public void setBrain(String v) { p.edit().putString("brain", v).apply(); }

    /** "openai" (any OpenAI-compatible endpoint) or "anthropic". */
    public String cloudKind() { return p.getString("cloudKind", "openai"); }
    public String cloudBase() { return p.getString("cloudBase", "https://generativelanguage.googleapis.com/v1beta/openai"); }
    public String cloudModel() { return p.getString("cloudModel", "gemini-2.5-flash"); }
    public String cloudKey() { return p.getString("cloudKey", ""); }
    public boolean vision() { return p.getBoolean("vision", true); }
    public void setCloud(String kind, String base, String model, String key, boolean vision) {
        p.edit().putString("cloudKind", kind).putString("cloudBase", base).putString("cloudModel", model)
                .putString("cloudKey", key).putBoolean("vision", vision).apply();
    }
    public boolean hasCloud() { return cloudKey().trim().length() > 0 || cloudBase().contains("localhost") || cloudBase().contains("192.168."); }

    public String modelUrl() { return p.getString("modelUrl", LocalLlm.DEFAULT_MODEL_URL); }
    public String tokenizerUrl() { return p.getString("tokUrl", LocalLlm.DEFAULT_TOKENIZER_URL); }
    public void setModelUrls(String m, String t) { p.edit().putString("modelUrl", m).putString("tokUrl", t).apply(); }

    public File modelDir() {
        File d = new File(ctx.getExternalFilesDir(null), "model");
        if (!d.exists()) d.mkdirs();
        return d;
    }
    public File modelFile() { return new File(modelDir(), "model.onnx"); }
    public File tokenizerFile() { return new File(modelDir(), "tokenizer.json"); }
    public boolean hasLocal() { return modelFile().length() > 1000000 && tokenizerFile().length() > 1000; }

    public int maxSteps() { return p.getInt("maxSteps", 20); }
    public void setMaxSteps(int n) { p.edit().putInt("maxSteps", n).apply(); }

    public boolean logScreens() { return p.getBoolean("logScreens", true); }
    public void setLogScreens(boolean b) { p.edit().putBoolean("logScreens", b).apply(); }

    public int bubbleY() { return p.getInt("bubbleY", 600); }
    public void setBubbleY(int y) { p.edit().putInt("bubbleY", y).apply(); }

    public boolean bubbleHidden() { return p.getBoolean("bubbleHidden", false); }
    public void setBubbleHidden(boolean h) { p.edit().putBoolean("bubbleHidden", h).apply(); }
}
