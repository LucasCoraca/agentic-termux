package com.termux.app;

import android.content.Context;
import android.content.pm.PackageManager;

import androidx.core.content.ContextCompat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.Calendar;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the phone tools (calendar, notifications, alarms) share: asking the user for an Android
 * permission while they are looking at the chat, and reading dates the model writes.
 */
public final class AgentPhone {

    /** The chat screen, while it is in front: it can show Android's permission prompt. */
    public interface Asker {
        /** Shows the prompt; {@code done} runs when the user has answered. Any thread. */
        void ask(String[] permissions, Runnable done);
    }

    private static volatile Asker sAsker;

    private AgentPhone() {
    }

    public static void setAsker(Asker asker) {
        sAsker = asker;
    }

    public static void clearAsker(Asker asker) {
        if (sAsker == asker) {
            sAsker = null;
        }
    }

    public static boolean granted(Context context, String... permissions) {
        for (String p : permissions) {
            if (ContextCompat.checkSelfPermission(context, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    /**
     * True when the permissions are held. If they are not and the user is looking at the chat,
     * Android's prompt is shown and this waits for the answer.
     */
    public static boolean ensure(Context context, String... permissions) {
        if (granted(context, permissions)) {
            return true;
        }
        Asker asker = sAsker;
        if (asker == null) {
            return false;
        }
        CountDownLatch latch = new CountDownLatch(1);
        asker.ask(permissions, latch::countDown);
        try {
            latch.await(2, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return granted(context, permissions);
    }

    private static final Pattern DATE_TIME = Pattern.compile(
            "(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ tT]+(\\d{1,2}):(\\d{2}))?.*");
    private static final Pattern DAY_TIME = Pattern.compile("(today|tomorrow)(?:\\s+(?:at\\s+)?(\\d{1,2}):(\\d{2}))?");

    /**
     * Reads "2026-12-15 14:00", "2026-12-15", "today", "tomorrow 09:30" in the phone's time zone.
     *
     * @return {millis, 1 if a time of day was given else 0}
     * @throws IllegalArgumentException when it is none of those
     */
    static long[] parseTime(String text) {
        String s = text == null ? "" : text.trim().toLowerCase(java.util.Locale.ROOT);
        Calendar c = Calendar.getInstance();
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        Matcher m = DAY_TIME.matcher(s);
        String hour, minute;
        if (m.matches()) {
            if (m.group(1).equals("tomorrow")) {
                c.add(Calendar.DAY_OF_MONTH, 1);
            }
            hour = m.group(2);
            minute = m.group(3);
        } else {
            m = DATE_TIME.matcher(s);
            if (!m.matches()) {
                throw new IllegalArgumentException("\"" + text + "\" is not a date. Write it as 2026-12-15 14:00"
                        + " (or 2026-12-15, today, tomorrow 09:30).");
            }
            c.setLenient(false);
            c.set(Calendar.YEAR, Integer.parseInt(m.group(1)));
            c.set(Calendar.MONTH, Integer.parseInt(m.group(2)) - 1);
            c.set(Calendar.DAY_OF_MONTH, Integer.parseInt(m.group(3)));
            hour = m.group(4);
            minute = m.group(5);
        }
        c.set(Calendar.HOUR_OF_DAY, hour == null ? 0 : Integer.parseInt(hour));
        c.set(Calendar.MINUTE, minute == null ? 0 : Integer.parseInt(minute));
        try {
            return new long[] {c.getTimeInMillis(), hour == null ? 0 : 1};
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("\"" + text + "\" is not a real date or time.");
        }
    }

    // ---- small helpers for the tools' JSON ----

    static String string(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : "";
    }

    static int integer(JsonObject args, String key, int fallback) {
        try {
            return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsInt() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    static boolean bool(JsonObject args, String key) {
        try {
            return args != null && args.has(key) && !args.get(key).isJsonNull() && args.get(key).getAsBoolean();
        } catch (RuntimeException e) {
            return "true".equalsIgnoreCase(string(args, key));
        }
    }

    static JsonObject text(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", description);
        return o;
    }

    static JsonObject number(String description) {
        JsonObject o = text(description);
        o.addProperty("type", "integer");
        return o;
    }

    static JsonObject flag(String description) {
        JsonObject o = text(description);
        o.addProperty("type", "boolean");
        return o;
    }

    static JsonObject action(String... values) {
        JsonObject o = text("What to do.");
        JsonArray array = new JsonArray();
        for (String v : values) {
            array.add(v);
        }
        o.add("enum", array);
        return o;
    }

    static JsonObject params(JsonObject props) {
        JsonArray required = new JsonArray();
        required.add("action");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        params.add("properties", props);
        params.add("required", required);
        return params;
    }
}
