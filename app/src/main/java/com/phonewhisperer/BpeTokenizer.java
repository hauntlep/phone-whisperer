package com.phonewhisperer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Byte-level BPE as used by Qwen2/2.5, read straight from a Hugging Face tokenizer.json. */
public final class BpeTokenizer {
    private final Map<String, Integer> vocab = new HashMap<>();
    private final String[] idToTok;
    private final Map<String, Integer> ranks = new HashMap<>();
    private final Map<String, Integer> added = new LinkedHashMap<>();
    private final Pattern split, addedPat;
    private final boolean nfc;
    private static final char[] B2U = new char[256];
    private static final Map<Character, Integer> U2B = new HashMap<>();
    private final Map<String, int[]> cache = new LinkedHashMap<String, int[]>(4096, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, int[]> e) { return size() > 20000; }
    };

    static {
        // GPT-2 byte-to-unicode table.
        List<Integer> bs = new ArrayList<>();
        for (int b = '!'; b <= '~'; b++) bs.add(b);
        for (int b = 0xA1; b <= 0xAC; b++) bs.add(b);
        for (int b = 0xAE; b <= 0xFF; b++) bs.add(b);
        int n = 0;
        boolean[] has = new boolean[256];
        for (int b : bs) { B2U[b] = (char) b; has[b] = true; }
        for (int b = 0; b < 256; b++) if (!has[b]) { B2U[b] = (char) (256 + n); n++; }
        for (int b = 0; b < 256; b++) U2B.put(B2U[b], b);
    }

    public static final String DEFAULT_SPLIT =
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+";

    public BpeTokenizer(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        JSONObject model = root.getJSONObject("model");
        JSONObject v = model.getJSONObject("vocab");
        int max = 0;
        JSONArray names = v.names();
        for (int i = 0; i < names.length(); i++) {
            String k = names.getString(i);
            int id = v.getInt(k);
            vocab.put(k, id);
            max = Math.max(max, id);
        }
        JSONArray at = root.optJSONArray("added_tokens");
        if (at != null) for (int i = 0; i < at.length(); i++) {
            JSONObject t = at.getJSONObject(i);
            added.put(t.getString("content"), t.getInt("id"));
            max = Math.max(max, t.getInt("id"));
        }
        idToTok = new String[max + 1];
        for (Map.Entry<String, Integer> e : vocab.entrySet()) idToTok[e.getValue()] = e.getKey();
        for (Map.Entry<String, Integer> e : added.entrySet()) idToTok[e.getValue()] = e.getKey();
        JSONArray merges = model.getJSONArray("merges");
        for (int i = 0; i < merges.length(); i++) {
            Object m = merges.get(i);
            String a, b;
            if (m instanceof JSONArray) { a = ((JSONArray) m).getString(0); b = ((JSONArray) m).getString(1); }
            else { String s = (String) m; int sp = s.indexOf(' ', 1); a = s.substring(0, sp); b = s.substring(sp + 1); }
            ranks.put(a + "\u0000" + b, i);
        }
        String pat = findSplit(root.opt("pre_tokenizer"));
        split = compileSplit(pat == null ? DEFAULT_SPLIT : pat);
        JSONObject norm = root.optJSONObject("normalizer");
        nfc = norm != null && norm.toString().contains("NFC");
        StringBuilder ap = new StringBuilder();
        List<String> keys = new ArrayList<>(added.keySet());
        java.util.Collections.sort(keys, new java.util.Comparator<String>() {
            public int compare(String x, String y) { return y.length() - x.length(); }
        });
        for (String k : keys) { if (ap.length() > 0) ap.append('|'); ap.append(Pattern.quote(k)); }
        addedPat = ap.length() > 0 ? Pattern.compile(ap.toString()) : null;
    }

    private static String findSplit(Object pre) {
        if (pre instanceof JSONObject) {
            JSONObject o = (JSONObject) pre;
            if ("Split".equals(o.optString("type"))) {
                JSONObject p = o.optJSONObject("pattern");
                if (p != null && p.has("Regex")) return p.optString("Regex");
            }
            JSONArray seq = o.optJSONArray("pretokenizers");
            if (seq != null) for (int i = 0; i < seq.length(); i++) {
                String r = findSplit(seq.opt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    public int id(String token) {
        Integer a = added.get(token);
        if (a != null) return a;
        Integer v = vocab.get(token);
        return v == null ? -1 : v;
    }

    public int vocabSize() { return idToTok.length; }

    public List<Integer> encode(String text) {
        List<Integer> out = new ArrayList<>();
        if (addedPat == null) { encodeOrdinary(text, out); return out; }
        Matcher m = addedPat.matcher(text);
        int last = 0;
        while (m.find()) {
            if (m.start() > last) encodeOrdinary(text.substring(last, m.start()), out);
            out.add(added.get(m.group()));
            last = m.end();
        }
        if (last < text.length()) encodeOrdinary(text.substring(last), out);
        return out;
    }

    /** Android's regex engine (ICU) is already Unicode-aware and rejects UNICODE_CHARACTER_CLASS; desktop Java needs it. */
    static Pattern compileSplit(String pat) {
        try {
            return Pattern.compile(pat, Pattern.UNICODE_CHARACTER_CLASS);
        } catch (IllegalArgumentException e) {
            return Pattern.compile(pat);
        }
    }

    private void encodeOrdinary(String text, List<Integer> out) {
        if (nfc) text = Normalizer.normalize(text, Normalizer.Form.NFC);
        Matcher m = split.matcher(text);
        while (m.find()) {
            String piece = m.group();
            int[] ids;
            synchronized (cache) { ids = cache.get(piece); }
            if (ids == null) {
                ids = bpe(piece);
                synchronized (cache) { cache.put(piece, ids); }
            }
            for (int id : ids) out.add(id);
        }
    }

    private int[] bpe(String piece) {
        byte[] bytes = piece.getBytes(StandardCharsets.UTF_8);
        List<String> parts = new ArrayList<>(bytes.length);
        for (byte b : bytes) parts.add(String.valueOf(B2U[b & 0xff]));
        while (parts.size() > 1) {
            int best = Integer.MAX_VALUE, at = -1;
            for (int i = 0; i + 1 < parts.size(); i++) {
                Integer r = ranks.get(parts.get(i) + "\u0000" + parts.get(i + 1));
                if (r != null && r < best) { best = r; at = i; }
            }
            if (at < 0) break;
            String a = parts.get(at), b = parts.get(at + 1);
            List<String> next = new ArrayList<>(parts.size());
            for (int i = 0; i < parts.size(); ) {
                if (i + 1 < parts.size() && parts.get(i).equals(a) && parts.get(i + 1).equals(b)) { next.add(a + b); i += 2; }
                else { next.add(parts.get(i)); i++; }
            }
            parts = next;
        }
        int[] ids = new int[parts.size()];
        int n = 0;
        for (String p : parts) {
            Integer id = vocab.get(p);
            if (id != null) ids[n++] = id;
            else for (int k = 0; k < p.length(); k++) { // unknown piece: fall back to single bytes
                Integer bid = vocab.get(String.valueOf(p.charAt(k)));
                if (bid != null) { if (n == ids.length) ids = java.util.Arrays.copyOf(ids, ids.length * 2 + 1); ids[n++] = bid; }
            }
        }
        return n == ids.length ? ids : java.util.Arrays.copyOf(ids, n);
    }

    public String decode(List<Integer> ids, boolean skipSpecial) {
        StringBuilder sb = new StringBuilder();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        for (int id : ids) {
            if (id < 0 || id >= idToTok.length || idToTok[id] == null) continue;
            String t = idToTok[id];
            if (added.containsKey(t)) {
                flush(bo, sb);
                if (!skipSpecial) sb.append(t);
                continue;
            }
            for (int k = 0; k < t.length(); k++) {
                Integer b = U2B.get(t.charAt(k));
                if (b != null) bo.write(b);
            }
        }
        flush(bo, sb);
        return sb.toString();
    }

    private static void flush(ByteArrayOutputStream bo, StringBuilder sb) {
        if (bo.size() > 0) { sb.append(new String(bo.toByteArray(), StandardCharsets.UTF_8)); bo.reset(); }
    }
}
