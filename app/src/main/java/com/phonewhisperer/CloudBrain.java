package com.phonewhisperer;

import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;

/** Your own API key: any OpenAI-compatible endpoint (Gemini, Groq, OpenRouter, a PC on your Wi-Fi) or Anthropic. */
public final class CloudBrain implements Brain {
    private final String kind, base, model, key;
    private final boolean vision;

    public CloudBrain(Prefs p) {
        kind = p.cloudKind();
        String b = p.cloudBase().trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        base = b;
        model = p.cloudModel().trim();
        key = p.cloudKey().trim();
        vision = p.vision();
    }

    @Override public String name() { return model + ("anthropic".equals(kind) ? " (Anthropic)" : ""); }
    @Override public boolean seesImages() { return vision; }

    public static final String VISION_NOTE = "\nA screenshot of the screen is attached. Things drawn as pictures may be missing from the element list; "
            + "for those you may use {\"action\":\"tap_xy\",\"x\":X,\"y\":Y} or {\"action\":\"long_press_xy\",\"x\":X,\"y\":Y} with pixel positions in the screenshot.";

    @Override
    public String complete(String system, String user, Bitmap shot) throws Exception {
        String img = null;
        int iw = 0, ih = 0;
        if (shot != null && vision) {
            Bitmap s = shot;
            if (s.getWidth() > 720) s = Bitmap.createScaledBitmap(shot, 720, Math.round(shot.getHeight() * 720f / shot.getWidth()), true);
            iw = s.getWidth();
            ih = s.getHeight();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            s.compress(Bitmap.CompressFormat.JPEG, 70, bo);
            img = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
            system = system + VISION_NOTE + " The screenshot is " + iw + "x" + ih + " pixels.";
        }
        Map<String, String> h = new HashMap<>();
        if ("anthropic".equals(kind)) {
            h.put("x-api-key", key);
            h.put("anthropic-version", "2023-06-01");
            JSONArray content = new JSONArray();
            if (img != null) content.put(new JSONObject().put("type", "image").put("source",
                    new JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", img)));
            content.put(new JSONObject().put("type", "text").put("text", user));
            JSONObject body = new JSONObject().put("model", model).put("max_tokens", 400).put("system", system)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", content)));
            String url = base.contains("anthropic.com") ? base + (base.endsWith("/v1") ? "" : "/v1") + "/messages" : base + "/messages";
            JSONObject r = new JSONObject(Util.postJson(url, h, body.toString(), 90000));
            JSONArray c = r.getJSONArray("content");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < c.length(); i++) if ("text".equals(c.getJSONObject(i).optString("type"))) out.append(c.getJSONObject(i).getString("text"));
            return out.toString();
        }
        if (key.length() > 0) h.put("Authorization", "Bearer " + key);
        JSONObject userMsg = new JSONObject().put("role", "user");
        if (img != null) {
            userMsg.put("content", new JSONArray()
                    .put(new JSONObject().put("type", "text").put("text", user))
                    .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/jpeg;base64," + img))));
        } else userMsg.put("content", user);
        JSONObject body = new JSONObject().put("model", model).put("temperature", 0.1).put("max_tokens", 400)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "system").put("content", system)).put(userMsg));
        JSONObject r = new JSONObject(Util.postJson(base + "/chat/completions", h, body.toString(), 90000));
        return r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "");
    }

    /** Ready-made settings for free or cheap providers. */
    public static final String[][] PRESETS = {
            {"Google Gemini (free tier)", "openai", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash", "aistudio.google.com"},
            {"Groq (free tier)", "openai", "https://api.groq.com/openai/v1", "meta-llama/llama-4-scout-17b-16e-instruct", "console.groq.com"},
            {"OpenRouter", "openai", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash", "openrouter.ai"},
            {"Anthropic", "anthropic", "https://api.anthropic.com/v1", "claude-haiku-5-5", "console.anthropic.com"},
            {"PC on my Wi-Fi (Ollama / LM Studio)", "openai", "http://192.168.1.10:11434/v1", "qwen2.5:7b", ""},
    };
}
