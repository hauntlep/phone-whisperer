package com.phonewhisperer;

import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class Util {
    private Util() {}

    public static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Runs r on the main thread and waits for it (at most 3 s). */
    public static void onMainSync(final Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) { r.run(); return; }
        final CountDownLatch l = new CountDownLatch(1);
        MAIN.post(new Runnable() { public void run() { try { r.run(); } finally { l.countDown(); } } });
        try { l.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    public static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Stopped(); }
    }

    /** Thrown to unwind a run when the user presses Stop. */
    public static class Stopped extends RuntimeException { public Stopped() { super("Stopped"); } }

    public static String readFile(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try { return new String(readAll(in), StandardCharsets.UTF_8); } finally { in.close(); }
    }

    public static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        return bo.toByteArray();
    }

    public static void writeFile(File f, String s) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        OutputStream o = new FileOutputStream(tmp);
        try { o.write(s.getBytes(StandardCharsets.UTF_8)); } finally { o.close(); }
        if (!tmp.renameTo(f)) throw new IOException("rename failed for " + f);
    }

    public static void appendFile(File f, String line) throws IOException {
        OutputStream o = new FileOutputStream(f, true);
        try { o.write((line + "\n").getBytes(StandardCharsets.UTF_8)); } finally { o.close(); }
    }

    public static long copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[1 << 16];
        long t = 0;
        int n;
        while ((n = in.read(b)) > 0) { out.write(b, 0, n); t += n; }
        return t;
    }

    /** POSTs JSON and returns the response body; throws with the body on HTTP errors. */
    public static String postJson(String url, Map<String, String> headers, String body, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(timeoutMs);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        OutputStream o = c.getOutputStream();
        o.write(body.getBytes(StandardCharsets.UTF_8));
        o.close();
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String resp = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        c.disconnect();
        if (code >= 400) throw new IOException("HTTP " + code + ": " + clip(resp, 300));
        return resp;
    }

    public static String clip(String s, int n) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        return s.length() <= n ? s : s.substring(0, n - 1) + "…";
    }

    public static String norm(CharSequence cs) {
        if (cs == null) return "";
        return cs.toString().replaceAll("\\s+", " ").trim();
    }

    /** Pulls the first balanced {...} JSON object out of model text. */
    public static String firstJsonObject(String s) {
        int start = s.indexOf('{');
        while (start >= 0) {
            int depth = 0;
            boolean inStr = false, esc = false;
            for (int i = start; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (inStr) {
                    if (esc) esc = false;
                    else if (ch == '\\') esc = true;
                    else if (ch == '"') inStr = false;
                } else if (ch == '"') inStr = true;
                else if (ch == '{') depth++;
                else if (ch == '}') { depth--; if (depth == 0) return s.substring(start, i + 1); }
            }
            start = s.indexOf('{', start + 1);
        }
        return null;
    }
}
