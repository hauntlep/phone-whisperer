package com.phonewhisperer;

import java.io.File;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * Runs a Qwen-style ONNX model (inputs input_ids, attention_mask, [position_ids], past_key_values.N.key/value;
 * outputs logits, present.N.key/value) with a KV cache, greedy decoding. No Android classes, so it is tested on a PC.
 */
public final class LocalLlm implements AutoCloseable {
    public static final String DEFAULT_MODEL_URL = "https://huggingface.co/onnx-community/Qwen2.5-0.5B-Instruct/resolve/main/onnx/model_q4.onnx";
    public static final String DEFAULT_TOKENIZER_URL = "https://huggingface.co/onnx-community/Qwen2.5-0.5B-Instruct/resolve/main/tokenizer.json";

    private final OrtEnvironment env;
    private final OrtSession session;
    public final BpeTokenizer tok;
    private final int layers, kvHeads, headDim;
    private final boolean hasPos;
    private final Set<String> presentNames = new HashSet<>();
    private volatile boolean stop;

    public interface Progress { void onToken(int n); }

    public LocalLlm(File model, BpeTokenizer tokenizer, int threads) throws Exception {
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions so = new OrtSession.SessionOptions();
        so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        so.setIntraOpNumThreads(Math.max(1, threads));
        session = env.createSession(model.getAbsolutePath(), so);
        tok = tokenizer;
        int l = 0, h = -1, d = -1;
        boolean pos = false;
        for (Map.Entry<String, NodeInfo> e : session.getInputInfo().entrySet()) {
            String n = e.getKey();
            if (n.equals("position_ids")) pos = true;
            if (n.startsWith("past_key_values.") && n.endsWith(".key")) {
                l++;
                long[] shape = ((TensorInfo) e.getValue().getInfo()).getShape();
                h = (int) shape[1];
                d = (int) shape[3];
            }
        }
        if (l == 0 || h <= 0 || d <= 0) throw new IllegalStateException("This model file doesn't have the inputs Phone Whisperer expects (past_key_values.N.key).");
        layers = l; kvHeads = h; headDim = d; hasPos = pos;
        for (int i = 0; i < layers; i++) { presentNames.add("present." + i + ".key"); presentNames.add("present." + i + ".value"); }
    }

    public void cancel() { stop = true; }

    /** Qwen chat format. The assistant turn is opened and seeded with prefix (for example "{"). */
    public static String chat(String system, String user, String prefix) {
        return "<|im_start|>system\n" + system + "<|im_end|>\n<|im_start|>user\n" + user + "<|im_end|>\n<|im_start|>assistant\n" + (prefix == null ? "" : prefix);
    }

    public String generate(String prompt, int maxNew, Progress progress) throws Exception {
        List<Integer> ids = tok.encode(prompt);
        List<Integer> out = generateIds(ids, maxNew, progress);
        return tok.decode(out, true);
    }

    public List<Integer> generateIds(List<Integer> prompt, int maxNew, Progress progress) throws Exception {
        stop = false;
        Set<Integer> stops = new HashSet<>();
        for (String s : new String[]{"<|im_end|>", "<|endoftext|>"}) { int id = tok.id(s); if (id >= 0) stops.add(id); }
        Map<String, OnnxTensor> past = new HashMap<>();
        for (int i = 0; i < layers; i++) {
            past.put("past_key_values." + i + ".key", OnnxTensor.createTensor(env, FloatBuffer.allocate(0), new long[]{1, kvHeads, 0, headDim}));
            past.put("past_key_values." + i + ".value", OnnxTensor.createTensor(env, FloatBuffer.allocate(0), new long[]{1, kvHeads, 0, headDim}));
        }
        List<OnnxTensor> firstPast = new ArrayList<>(past.values());
        OrtSession.Result prev = null;
        List<Integer> generated = new ArrayList<>();
        int pastLen = 0;
        try {
            int chunk = 32;
            float[] lastLogits = null;
            for (int s = 0; s < prompt.size(); s += chunk) {
                if (stop) throw new Util.Stopped();
                int e = Math.min(prompt.size(), s + chunk);
                boolean last = e == prompt.size();
                OrtSession.Result r = step(prompt.subList(s, e), pastLen, past, last);
                pastLen += e - s;
                if (prev != null) prev.close();
                prev = r;
                past = presents(r);
                if (last) lastLogits = lastRow(r);
            }
            for (int t = 0; t < maxNew; t++) {
                if (stop) throw new Util.Stopped();
                int next = argmax(lastLogits);
                if (stops.contains(next)) break;
                generated.add(next);
                if (progress != null) progress.onToken(generated.size());
                List<Integer> one = new ArrayList<>(1);
                one.add(next);
                OrtSession.Result r = step(one, pastLen, past, true);
                pastLen++;
                prev.close();
                prev = r;
                past = presents(r);
                lastLogits = lastRow(r);
            }
        } finally {
            if (prev != null) prev.close();
            for (OnnxTensor t : firstPast) t.close();
        }
        return generated;
    }

    private OrtSession.Result step(List<Integer> ids, int pastLen, Map<String, OnnxTensor> past, boolean wantLogits) throws Exception {
        int n = ids.size();
        long[] idArr = new long[n], pos = new long[n], mask = new long[pastLen + n];
        for (int i = 0; i < n; i++) { idArr[i] = ids.get(i); pos[i] = pastLen + i; }
        java.util.Arrays.fill(mask, 1L);
        Map<String, OnnxTensor> in = new HashMap<>(past);
        OnnxTensor a = OnnxTensor.createTensor(env, LongBuffer.wrap(idArr), new long[]{1, n});
        OnnxTensor b = OnnxTensor.createTensor(env, LongBuffer.wrap(mask), new long[]{1, pastLen + n});
        OnnxTensor c = hasPos ? OnnxTensor.createTensor(env, LongBuffer.wrap(pos), new long[]{1, n}) : null;
        in.put("input_ids", a);
        in.put("attention_mask", b);
        if (c != null) in.put("position_ids", c);
        try {
            Set<String> want = new HashSet<>(presentNames);
            if (wantLogits) want.add("logits");
            return session.run(in, want);
        } finally {
            a.close(); b.close();
            if (c != null) c.close();
        }
    }

    private Map<String, OnnxTensor> presents(OrtSession.Result r) {
        Map<String, OnnxTensor> m = new HashMap<>();
        for (int i = 0; i < layers; i++) {
            m.put("past_key_values." + i + ".key", (OnnxTensor) r.get("present." + i + ".key").get());
            m.put("past_key_values." + i + ".value", (OnnxTensor) r.get("present." + i + ".value").get());
        }
        return m;
    }

    private static float[] lastRow(OrtSession.Result r) throws Exception {
        OnnxValue v = r.get("logits").get();
        OnnxTensor t = (OnnxTensor) v;
        long[] shape = t.getInfo().getShape();
        int vocab = (int) shape[shape.length - 1];
        FloatBuffer fb = t.getFloatBuffer();
        int rows = fb.capacity() / vocab;
        float[] row = new float[vocab];
        fb.position((rows - 1) * vocab);
        fb.get(row);
        return row;
    }

    private static int argmax(float[] x) {
        int b = 0;
        for (int i = 1; i < x.length; i++) if (x[i] > x[b]) b = i;
        return b;
    }

    @Override public void close() throws Exception { session.close(); }
}
