package com.termux.agent.core.routine;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * When a routine runs, read from a short text:
 * <ul>
 *   <li>once: {@code in 30m}, {@code tomorrow at 9am}, {@code today at 18:30}, {@code 2026-12-25 09:00}</li>
 *   <li>at an interval: {@code every 2h}, {@code every 45m}, {@code hourly}</li>
 *   <li>at a time of day: {@code daily at 7am}, {@code weekdays at 8:30}, {@code weekends at 10},
 *       {@code every monday at 9am}, {@code mon, wed and fri at 18:00}</li>
 *   <li>a cron line: {@code 0 9 * * 1-5} (minute hour day-of-month month day-of-week)</li>
 * </ul>
 * Relative forms count from the anchor: the moment the schedule was set.
 */
public final class Schedule {

    /** Routines cannot run more often than this. */
    public static final long MIN_INTERVAL_MILLIS = 15 * 60_000L;

    public static final String FORMATS = "\"in 30m\", \"tomorrow at 9am\", \"2026-12-25 09:00\" (once);"
            + " \"every 2h\", \"hourly\" (interval, at least 15 minutes); \"daily at 7am\", \"weekdays at 8:30\","
            + " \"every monday at 9am\", \"mon, wed and fri at 18:00\"; or a cron line like \"0 9 * * 1-5\"";

    private static final String TIME = "(\\d{1,2})(?:[:h.](\\d{2}))?\\s*(am|pm)?";
    private static final String UNIT = "(m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days|w|week|weeks)";
    private static final Pattern IN = Pattern.compile("in\\s+(\\d+)\\s*" + UNIT);
    private static final Pattern EVERY = Pattern.compile("(?:every\\s+)?(\\d+)\\s*" + UNIT);
    private static final Pattern DAY_AT = Pattern.compile("(today|tomorrow)\\s+(?:at\\s+)?" + TIME);
    private static final Pattern DATE = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ t]+(?:at\\s+)?" + TIME + ")?");
    private static final Pattern DAYS_AT = Pattern.compile("(.+?)\\s+(?:at\\s+)?" + TIME);
    private static final Pattern CRON = Pattern.compile("[0-9*/,\\-]+(\\s+[0-9*/,\\-]+){4}");
    private static final String[] FULL_DAY_NAMES = {"sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"};

    private enum Kind { ONCE, INTERVAL, TIMES }

    private final Kind kind;
    private final TimeZone zone;
    private final long at;        // ONCE: when. INTERVAL: the anchor.
    private final long interval;  // INTERVAL
    private final boolean[] minutes, hours, daysOfMonth, months, daysOfWeek; // TIMES
    private final boolean anyDayOfMonth, anyDayOfWeek;

    private Schedule(Kind kind, TimeZone zone, long at, long interval, boolean[][] sets, boolean anyDom, boolean anyDow) {
        this.kind = kind;
        this.zone = zone;
        this.at = at;
        this.interval = interval;
        this.minutes = sets == null ? null : sets[0];
        this.hours = sets == null ? null : sets[1];
        this.daysOfMonth = sets == null ? null : sets[2];
        this.months = sets == null ? null : sets[3];
        this.daysOfWeek = sets == null ? null : sets[4];
        this.anyDayOfMonth = anyDom;
        this.anyDayOfWeek = anyDow;
    }

    /** @throws IllegalArgumentException with a message for whoever wrote the text */
    public static Schedule parse(String text, long anchor, TimeZone zone) {
        String s = text == null ? "" : text.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (s.isEmpty()) {
            throw new IllegalArgumentException("the schedule is empty. Use one of: " + FORMATS + ".");
        }
        Matcher m = IN.matcher(s);
        if (m.matches()) {
            return new Schedule(Kind.ONCE, zone, anchor + Long.parseLong(m.group(1)) * unit(m.group(2)), 0, null, true, true);
        }
        if (s.equals("hourly") || s.equals("every hour")) {
            return new Schedule(Kind.INTERVAL, zone, anchor, 3_600_000L, null, true, true);
        }
        m = EVERY.matcher(s);
        if (m.matches()) {
            long every = Long.parseLong(m.group(1)) * unit(m.group(2));
            if (every < MIN_INTERVAL_MILLIS) {
                throw new IllegalArgumentException("a routine can run every 15 minutes at most.");
            }
            return new Schedule(Kind.INTERVAL, zone, anchor, every, null, true, true);
        }
        m = DAY_AT.matcher(s);
        if (m.matches()) {
            int[] time = time(m.group(2), m.group(3), m.group(4));
            Calendar c = Calendar.getInstance(zone);
            c.setTimeInMillis(anchor);
            if (m.group(1).equals("tomorrow")) {
                c.add(Calendar.DAY_OF_MONTH, 1);
            }
            setTime(c, time[0], time[1]);
            return new Schedule(Kind.ONCE, zone, c.getTimeInMillis(), 0, null, true, true);
        }
        m = DATE.matcher(s);
        if (m.matches()) {
            int[] time = m.group(4) == null ? new int[] {9, 0} : time(m.group(4), m.group(5), m.group(6));
            Calendar c = Calendar.getInstance(zone);
            c.clear();
            c.setLenient(false);
            try {
                c.set(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) - 1, Integer.parseInt(m.group(3)), time[0], time[1], 0);
                return new Schedule(Kind.ONCE, zone, c.getTimeInMillis(), 0, null, true, true);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("\"" + text.trim() + "\" is not a real date.");
            }
        }
        if (CRON.matcher(s).matches()) {
            String[] f = s.split(" ");
            boolean[][] sets = {
                    field(f[0], 0, 59, 60), field(f[1], 0, 23, 24), field(f[2], 1, 31, 32), field(f[3], 1, 12, 13),
                    dayOfWeekField(f[4])};
            return new Schedule(Kind.TIMES, zone, 0, 0, sets, f[2].equals("*"), f[4].equals("*"));
        }
        m = DAYS_AT.matcher(s);
        if (m.matches()) {
            boolean[] days = days(m.group(1));
            if (days != null) {
                int[] time = time(m.group(2), m.group(3), m.group(4));
                boolean[][] sets = {only(60, time[1]), only(24, time[0]), all(32), all(13), days};
                boolean everyDay = true;
                for (boolean d : days) {
                    everyDay &= d;
                }
                return new Schedule(Kind.TIMES, zone, 0, 0, sets, true, everyDay);
            }
        }
        throw new IllegalArgumentException("could not read the schedule \"" + text.trim() + "\". Use one of: " + FORMATS + ".");
    }

    private static long unit(String u) {
        switch (u.charAt(0)) {
            case 'm':
                return 60_000L;
            case 'h':
                return 3_600_000L;
            case 'd':
                return 86_400_000L;
            default:
                return 7 * 86_400_000L;
        }
    }

    private static int[] time(String hour, String minute, String ampm) {
        int h = Integer.parseInt(hour);
        int min = minute == null ? 0 : Integer.parseInt(minute);
        if (ampm != null) {
            if (h < 1 || h > 12) {
                throw new IllegalArgumentException(hour + ampm + " is not a time of day.");
            }
            h = h % 12 + (ampm.equals("pm") ? 12 : 0);
        }
        if (h > 23 || min > 59) {
            throw new IllegalArgumentException(hour + ":" + (minute == null ? "00" : minute) + " is not a time of day.");
        }
        return new int[] {h, min};
    }

    private static void setTime(Calendar c, int hour, int minute) {
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
    }

    /** Sunday first. Null if the words are not days. */
    private static boolean[] days(String words) {
        String w = words.replaceFirst("^(every|each|on)\\s+", "").trim();
        boolean[] days = new boolean[7];
        if (w.equals("daily") || w.equals("day") || w.equals("everyday") || w.equals("every day")) {
            java.util.Arrays.fill(days, true);
            return days;
        }
        if (w.equals("weekdays") || w.equals("weekday") || w.equals("workdays") || w.equals("workday")) {
            for (int i = 1; i <= 5; i++) {
                days[i] = true;
            }
            return days;
        }
        if (w.equals("weekends") || w.equals("weekend")) {
            days[0] = days[6] = true;
            return days;
        }
        boolean any = false;
        for (String part : w.split("\\s*(?:,|&|\\band\\b|\\s)\\s*")) {
            if (part.isEmpty()) {
                continue;
            }
            int day = -1;
            for (int i = 0; i < 7; i++) {
                String full = FULL_DAY_NAMES[i];
                if (part.length() >= 3 && (full.startsWith(part) || (full + "s").equals(part) || (i == 3 && part.equals("weds")))) {
                    day = i;
                }
            }
            if (day < 0) {
                return null;
            }
            days[day] = true;
            any = true;
        }
        return any ? days : null;
    }

    private static boolean[] all(int size) {
        boolean[] set = new boolean[size];
        java.util.Arrays.fill(set, true);
        return set;
    }

    private static boolean[] only(int size, int value) {
        boolean[] set = new boolean[size];
        set[value] = true;
        return set;
    }

    private static boolean[] field(String field, int min, int max, int size) {
        boolean[] set = new boolean[size];
        for (String part : field.split(",")) {
            int step = 1;
            String range = part;
            int slash = part.indexOf('/');
            try {
                if (slash >= 0) {
                    step = Integer.parseInt(part.substring(slash + 1));
                    range = part.substring(0, slash);
                }
                int from = min, to = max;
                if (!range.equals("*")) {
                    int dash = range.indexOf('-');
                    from = Integer.parseInt(dash < 0 ? range : range.substring(0, dash));
                    to = dash < 0 ? (slash >= 0 ? max : from) : Integer.parseInt(range.substring(dash + 1));
                }
                if (step < 1 || from < min || to > max || from > to) {
                    throw new NumberFormatException();
                }
                for (int v = from; v <= to; v += step) {
                    set[v] = true;
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("\"" + field + "\" is not valid in a cron line (allowed here: " + min + "-" + max + ").");
            }
        }
        return set;
    }

    private static boolean[] dayOfWeekField(String field) {
        boolean[] eight = field(field, 0, 7, 8);
        boolean[] days = new boolean[7];
        for (int i = 0; i < 8; i++) {
            days[i % 7] |= eight[i]; // 7 is Sunday too
        }
        return days;
    }

    /** True if it runs one time only. */
    public boolean once() {
        return kind == Kind.ONCE;
    }

    /** The first run after {@code after}, or -1 if there is none. */
    public long next(long after) {
        if (kind == Kind.ONCE) {
            return at > after ? at : -1;
        }
        if (kind == Kind.INTERVAL) {
            long steps = after < at ? 1 : (after - at) / interval + 1;
            return at + steps * interval;
        }
        Calendar day = Calendar.getInstance(zone);
        day.setTimeInMillis(after);
        setTime(day, 0, 0);
        for (int i = 0; i < 366 * 5; i++) {
            boolean dom = daysOfMonth[day.get(Calendar.DAY_OF_MONTH)];
            boolean dow = daysOfWeek[day.get(Calendar.DAY_OF_WEEK) - 1];
            // As cron does: with both restricted, either one matching is enough.
            boolean dayMatches = anyDayOfMonth ? dow : anyDayOfWeek ? dom : (dom || dow);
            if (dayMatches && months[day.get(Calendar.MONTH) + 1]) {
                for (int h = 0; h < 24; h++) {
                    for (int min = 0; hours[h] && min < 60; min++) {
                        if (minutes[min]) {
                            Calendar c = (Calendar) day.clone();
                            setTime(c, h, min);
                            if (c.getTimeInMillis() > after) {
                                return c.getTimeInMillis();
                            }
                        }
                    }
                }
            }
            day.add(Calendar.DAY_OF_MONTH, 1);
        }
        return -1;
    }
}
