package com.phonewhisperer;

import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.provider.AlarmClock;
import android.provider.Settings;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Everyday commands that need no AI at all. Returns a result line, or null if the command isn't one of these. */
public final class QuickCommands {
    private final WhisperService svc;
    private final Actuator act;

    public QuickCommands(WhisperService s) { svc = s; act = s.actuator(); }

    private static Matcher m(String re, String s) {
        Matcher m = Pattern.compile("(?i)^(?:hey |ok |okay |please )?" + re + "[.!]?$").matcher(s.trim());
        return m.matches() ? m : null;
    }

    public String handle(String cmd) {
        String c = cmd.trim().replaceAll("\\s+", " ");
        if (c.toLowerCase(Locale.US).matches(".*\\b(and|then)\\b.*")) return null; // more than one thing: let the brain plan it
        Matcher x;
        if ((x = m("(?:open|launch|start|go to|run) (?:the )?(.+?)(?: app)?", c)) != null) {
            String name = x.group(1);
            String got = act.openApp(name);
            return got != null ? "Opened " + got + "." : null;
        }
        if (m("(?:go )?back", c) != null) { act.back(); return "Went back."; }
        if (m("(?:go )?home|home screen", c) != null) { act.home(); return "Went home."; }
        if (m("(?:show |open )?(?:recent apps|recents)", c) != null) { act.recents(); return "Opened recent apps."; }
        if (m("(?:show |open |pull down )?notifications", c) != null) { act.notifications(); return "Opened notifications."; }
        if (m("(?:show |open )?quick settings", c) != null) { act.quickSettings(); return "Opened quick settings."; }
        if (m("(?:take a |take )?screenshot", c) != null) { svc.overlay().hidePanel(); Util.sleep(400); act.screenshot(); return "Took a screenshot."; }
        if (m("lock (?:the )?(?:screen|phone)", c) != null) { act.lock(); return "Locked the phone."; }
        if ((x = m("scroll (up|down)", c)) != null) {
            Screen sc = Screen.capture(svc);
            act.scroll(sc.biggestList(), x.group(1).equalsIgnoreCase("down"), sc);
            return "Scrolled " + x.group(1).toLowerCase(Locale.US) + ".";
        }
        if ((x = m("(?:turn |switch )?(?:the )?(?:flashlight|torch|flash ?light)(?: (on|off))?|(?:turn|switch) (on|off) (?:the )?(?:flashlight|torch)", c)) != null) {
            String w = x.group(1) != null ? x.group(1) : x.group(2);
            return torch(w == null || w.equalsIgnoreCase("on"));
        }
        if ((x = m("set (?:an |the )?alarm (?:for |at )?(\\d{1,2})(?::(\\d{2}))? ?(am|pm|a\\.m\\.|p\\.m\\.)?", c)) != null) {
            int h = Integer.parseInt(x.group(1)), mi = x.group(2) == null ? 0 : Integer.parseInt(x.group(2));
            String ap = x.group(3) == null ? "" : x.group(3).toLowerCase(Locale.US);
            if (ap.startsWith("p") && h < 12) h += 12;
            if (ap.startsWith("a") && h == 12) h = 0;
            Intent i = new Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, mi)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            svc.startActivity(i);
            return String.format(Locale.US, "Set an alarm for %d:%02d.", h, mi);
        }
        if ((x = m("set (?:a )?timer (?:for )?(\\d+) ?(seconds?|secs?|minutes?|mins?|hours?|hrs?)", c)) != null) {
            int n = Integer.parseInt(x.group(1));
            String u = x.group(2).toLowerCase(Locale.US);
            int secs = u.startsWith("h") ? n * 3600 : u.startsWith("m") ? n * 60 : n;
            svc.startActivity(new Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return "Started a timer for " + n + " " + u + ".";
        }
        if ((x = m("(?:turn |volume )?(?:the )?volume (up|down)|volume (up|down)|(mute|unmute)(?: the)?(?: phone| volume| sound)?", c)) != null) {
            AudioManager am = (AudioManager) svc.getSystemService(Context.AUDIO_SERVICE);
            String w = x.group(1) != null ? x.group(1) : x.group(2) != null ? x.group(2) : x.group(3);
            int dir = w.equalsIgnoreCase("up") ? AudioManager.ADJUST_RAISE : w.equalsIgnoreCase("down") ? AudioManager.ADJUST_LOWER
                    : w.equalsIgnoreCase("mute") ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE;
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
            return "Volume " + w.toLowerCase(Locale.US) + ".";
        }
        if (m("(?:open |show )?(?:wi-?fi|wifi)(?: settings)?|(?:turn )?(?:on|off) (?:the )?wi-?fi|(?:turn )?wi-?fi (?:on|off)", c) != null) {
            svc.startActivity(new Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return "Opened the Wi-Fi switch. Android only lets you flip it yourself.";
        }
        if (m("(?:open |show )?bluetooth(?: settings)?|(?:turn )?(?:on|off) (?:the )?bluetooth|(?:turn )?bluetooth (?:on|off)", c) != null) {
            svc.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return "Opened Bluetooth settings.";
        }
        if ((x = m("(?:tap|click|press|hit|select) (?:on )?(?:the )?(.+?)(?: button)?", c)) != null) {
            Screen sc = Screen.capture(svc);
            Screen.El e = sc.find(x.group(1), null);
            if (e == null) return null;
            if (e.label.matches(Prompt.RISKY_WORDS)) {
                java.util.List<String> plan = new java.util.ArrayList<>();
                plan.add("Tap \"" + e.label + "\"");
                if (!svc.overlay().confirm("Okay to do this?", plan, "Do it")) return "Okay, I didn't tap it.";
            }
            act.tap(e);
            return "Tapped \"" + Util.clip(e.label, 40) + "\".";
        }
        if ((x = m("type (.+)", c)) != null) {
            Screen sc = Screen.capture(svc);
            Screen.El e = sc.firstEditable();
            if (e == null) return "I don't see a text box on the screen.";
            act.type(e, x.group(1));
            return "Typed it.";
        }
        if ((x = m("(?:search|look up|find) (?:for )?(.+?) (?:on|in) (.+)", c)) != null) return search(x.group(1), x.group(2));
        return null;
    }

    private String torch(boolean on) {
        try {
            CameraManager cm = (CameraManager) svc.getSystemService(Context.CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                Boolean f = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (Boolean.TRUE.equals(f)) { cm.setTorchMode(id, on); return "Flashlight " + (on ? "on." : "off."); }
            }
            return "This phone has no flashlight I can reach.";
        } catch (Exception e) {
            return "The flashlight is busy (the camera may be open).";
        }
    }

    private String search(String what, String app) {
        String got = act.openApp(app);
        if (got == null) return null;
        Util.sleep(2000);
        Screen sc = Screen.capture(svc);
        Screen.El box = null;
        for (Screen.El e : sc.els) {
            String l = (e.label + " " + (e.viewId == null ? "" : e.viewId)).toLowerCase(Locale.US);
            if (l.contains("search")) { box = e; if (e.editable) break; }
        }
        if (box == null) return "Opened " + got + ", but I couldn't find its search box. Try teaching me once.";
        if (!box.editable) { act.tap(box); Util.sleep(900); sc = Screen.capture(svc); }
        Screen.El field = sc.firstEditable();
        if (field == null) return "Opened " + got + "'s search, but no text box showed up.";
        act.type(field, what);
        Util.sleep(300);
        act.enter();
        return "Searched " + got + " for \"" + what + "\".";
    }
}
