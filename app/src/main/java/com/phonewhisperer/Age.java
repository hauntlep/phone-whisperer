package com.phonewhisperer;

import java.util.Calendar;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads how old a list row is from text like "3d", "1y", "2 weeks ago", "Yesterday" or "Mar 4, 2024". No Android classes. */
public final class Age {
    private Age() {}

    private static final Pattern REL_SHORT = Pattern.compile("(?i)(?<![\\w])(\\d{1,4})\\s?(s|sec|m|min|mins|h|hr|hrs|d|w|wk|wks|mo|mos|y|yr|yrs)(?![\\w])");
    private static final Pattern REL_LONG = Pattern.compile("(?i)(\\d{1,4}|an?|one)\\s+(second|minute|hour|day|week|month|year)s?\\s+ago");
    private static final Pattern MON_D_Y = Pattern.compile("(?i)\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?(?:,?\\s+(\\d{4}))?");
    private static final Pattern D_MON_Y = Pattern.compile("(?i)\\b(\\d{1,2})\\s+(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\.?(?:,?\\s+(\\d{4}))?");
    private static final Pattern ISO = Pattern.compile("\\b(\\d{4})-(\\d{1,2})-(\\d{1,2})\\b");
    private static final Pattern SLASH = Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})/(\\d{2,4})\\b");
    private static final Pattern MON_Y = Pattern.compile("(?i)\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\.?\\s+(\\d{4})\\b");
    private static final Pattern WEEKDAY = Pattern.compile("(?i)\\b(mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)(day)?\\b");
    private static final Pattern TIME = Pattern.compile("(?i)\\b\\d{1,2}:\\d{2}\\s?(am|pm)?\\b");

    /** Days since the row's date, or -1 if no date is found. */
    public static int days(String s, Calendar now) {
        if (s == null) return -1;
        Matcher m = REL_LONG.matcher(s);
        if (m.find()) {
            String n = m.group(1).toLowerCase(Locale.US);
            int k = n.startsWith("a") || n.equals("one") ? 1 : Integer.parseInt(n);
            return k * unitDays(m.group(2));
        }
        m = REL_SHORT.matcher(s);
        if (m.find()) return Integer.parseInt(m.group(1)) * unitDays(m.group(2));
        if (s.toLowerCase(Locale.US).contains("yesterday")) return 1;
        if (s.toLowerCase(Locale.US).matches(".*\\b(today|just now|now)\\b.*")) return 0;
        m = ISO.matcher(s);
        if (m.find()) return diff(now, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) - 1, Integer.parseInt(m.group(3)));
        m = MON_D_Y.matcher(s);
        if (m.find()) return monthDay(now, month(m.group(1)), Integer.parseInt(m.group(2)), m.group(3));
        m = D_MON_Y.matcher(s);
        if (m.find()) return monthDay(now, month(m.group(2)), Integer.parseInt(m.group(1)), m.group(3));
        m = MON_Y.matcher(s);
        if (m.find()) return diff(now, Integer.parseInt(m.group(2)), month(m.group(1)), 15);
        m = SLASH.matcher(s);
        if (m.find()) {
            int a = Integer.parseInt(m.group(1)), b = Integer.parseInt(m.group(2)), y = Integer.parseInt(m.group(3));
            if (y < 100) y += 2000;
            int mon = a > 12 ? b : a, day = a > 12 ? a : b; // month first unless it can't be
            return diff(now, y, mon - 1, day);
        }
        if (WEEKDAY.matcher(s).find()) return 3;
        if (TIME.matcher(s).find()) return 0;
        return -1;
    }

    private static int unitDays(String u) {
        u = u.toLowerCase(Locale.US);
        if (u.startsWith("y")) return 365;
        if (u.startsWith("mo")) return 30;
        if (u.startsWith("w")) return 7;
        if (u.startsWith("d")) return 1;
        return 0; // seconds, minutes, hours
    }

    private static int month(String m) {
        String[] ms = {"jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"};
        String k = m.toLowerCase(Locale.US).substring(0, 3);
        for (int i = 0; i < 12; i++) if (ms[i].equals(k)) return i;
        return 0;
    }

    private static int monthDay(Calendar now, int mon, int day, String year) {
        if (year != null) return diff(now, Integer.parseInt(year), mon, day);
        int y = now.get(Calendar.YEAR);
        int d = diff(now, y, mon, day);
        return d < 0 ? diff(now, y - 1, mon, day) : d; // a date with no year is in the past 12 months
    }

    private static int diff(Calendar now, int y, int mon, int day) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(y, mon, Math.max(1, Math.min(28, day)));
        long ms = now.getTimeInMillis() - c.getTimeInMillis();
        return (int) (ms / 86400000L);
    }
}
