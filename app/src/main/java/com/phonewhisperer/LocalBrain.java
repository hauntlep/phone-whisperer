package com.phonewhisperer;

import android.graphics.Bitmap;

/** The free brain: a small Qwen model running on the phone. */
public final class LocalBrain implements Brain {
    private static LocalLlm llm;
    private static long loadedSize;
    private final Prefs prefs;

    public LocalBrain(Prefs p) { prefs = p; }

    @Override public String name() { return "phone model"; }
    @Override public boolean seesImages() { return false; }

    public static synchronized LocalLlm get(Prefs p) throws Exception {
        long size = p.modelFile().length();
        if (llm != null && size == loadedSize) return llm;
        if (llm != null) { try { llm.close(); } catch (Exception ignored) { } llm = null; }
        BpeTokenizer tok = new BpeTokenizer(Util.readFile(p.tokenizerFile()));
        int cores = Runtime.getRuntime().availableProcessors();
        llm = new LocalLlm(p.modelFile(), tok, Math.max(2, Math.min(6, cores - 2)));
        loadedSize = size;
        return llm;
    }

    public static synchronized void release() {
        if (llm != null) { try { llm.close(); } catch (Exception ignored) { } llm = null; }
    }

    public static void cancel() { LocalLlm l = llm; if (l != null) l.cancel(); }

    @Override
    public String complete(String system, String user, Bitmap ignored) throws Exception {
        LocalLlm m = get(prefs);
        String out = m.generate(LocalLlm.chat(system, user, "{"), 96, null);
        return "{" + out;
    }
}
