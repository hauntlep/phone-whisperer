package com.phonewhisperer;

import java.util.List;

/**
 * The exact text the planner model sees. train/pw_format.py mirrors this file byte for byte,
 * so the model trained in Colab sees the same prompts the phone sends. Change both together.
 */
public final class Prompt {
    private Prompt() {}

    public static final String SYSTEM =
            "You are Phone Whisperer, an assistant that operates an Android phone for its owner.\n"
            + "Each turn you get the owner's task, the steps done so far and the elements on the screen.\n"
            + "Reply with exactly one JSON object for the next action, and nothing else.\n"
            + "Actions:\n"
            + "{\"action\":\"tap\",\"id\":N}\n"
            + "{\"action\":\"long_press\",\"id\":N}\n"
            + "{\"action\":\"type\",\"id\":N,\"text\":\"...\"}\n"
            + "{\"action\":\"scroll\",\"id\":N,\"dir\":\"down\"} (dir is up or down)\n"
            + "{\"action\":\"back\"}\n"
            + "{\"action\":\"home\"}\n"
            + "{\"action\":\"open_app\",\"name\":\"...\"}\n"
            + "{\"action\":\"wait\"}\n"
            + "{\"action\":\"ask\",\"question\":\"...\"} when the task is unclear or you need the owner\n"
            + "{\"action\":\"done\",\"summary\":\"...\"} when the task is finished\n"
            + "Add \"risky\":true to any action that sends, posts, shares, deletes, cancels, pays, buys or cannot be undone.\n"
            + "Only use ids that appear on the screen. If an example from the owner is given, follow the same steps.";

    /** One screen element. checked is null when the element can't be checked. */
    public static String elementLine(int id, String role, String label, String value, Boolean checked,
                                     boolean scrolls, boolean enabled) {
        StringBuilder b = new StringBuilder();
        b.append('[').append(id).append("] ").append(role);
        if (label != null && label.length() > 0) b.append(" \"").append(clean(label, 80)).append('"');
        if (value != null) b.append(" value=\"").append(clean(value, 60)).append('"');
        if (checked != null) b.append(checked ? " on" : " off");
        if (scrolls) b.append(" (scrolls)");
        if (!enabled) b.append(" (disabled)");
        return b.toString();
    }

    /** One line of "done so far" or of an owner's example. */
    public static String stepLine(int n, String action, String target, String text) {
        StringBuilder b = new StringBuilder();
        b.append(n).append(". ").append(action);
        if (target != null && target.length() > 0) b.append(" \"").append(clean(target, 60)).append('"');
        if (text != null && text.length() > 0) b.append(" text=\"").append(clean(text, 60)).append('"');
        return b.toString();
    }

    public static String user(String task, String app, List<String> example, List<String> history, List<String> screen) {
        StringBuilder b = new StringBuilder();
        b.append("Task: ").append(clean(task, 300)).append('\n');
        b.append("App: ").append(app == null || app.length() == 0 ? "unknown" : clean(app, 60)).append('\n');
        if (example != null && !example.isEmpty()) {
            b.append("Example from the owner:\n");
            for (String s : example) b.append(s).append('\n');
        }
        b.append("Done so far:\n");
        if (history == null || history.isEmpty()) b.append("nothing yet\n");
        else for (String s : history) b.append(s).append('\n');
        b.append("Screen:\n");
        for (String s : screen) b.append(s).append('\n');
        b.append("Reply with one JSON action.");
        return b.toString();
    }

    /** Canonical action JSON, fixed key order, so logged runs train the model on one form. */
    public static String action(String action, int id, String text, String dir, String name,
                                String question, String summary, boolean risky) {
        StringBuilder b = new StringBuilder("{\"action\":");
        q(b, action);
        if (id >= 0) b.append(",\"id\":").append(id);
        if (text != null) { b.append(",\"text\":"); q(b, text); }
        if (dir != null) { b.append(",\"dir\":"); q(b, dir); }
        if (name != null) { b.append(",\"name\":"); q(b, name); }
        if (question != null) { b.append(",\"question\":"); q(b, question); }
        if (summary != null) { b.append(",\"summary\":"); q(b, summary); }
        if (risky) b.append(",\"risky\":true");
        return b.append('}').toString();
    }

    /** Words that make an action need the owner's tap first. */
    public static final String RISKY_WORDS =
            "(?i).*\\b(send|post|share|publish|delete|remove|erase|clear|cancel|unsubscribe|end|terminate|hide|archive|block|report|"
            + "unfriend|unfollow|leave|pay|buy|purchase|order|checkout|subscribe|confirm|transfer|reset|sign out|log out|uninstall)\\b.*";

    public static String clean(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ').replace('"', '\'').replaceAll("\\s+", " ").trim();
        if (s.length() > max) s = s.substring(0, max - 1).trim() + "…";
        return s;
    }

    private static void q(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        b.append('"');
    }
}
