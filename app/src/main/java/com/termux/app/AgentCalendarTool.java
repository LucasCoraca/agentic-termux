package com.termux.app;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract;

import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** The phone's calendar: what is coming up, and adding or removing events. */
public final class AgentCalendarTool implements Tool {

    public static final String NAME = "calendar";

    private static final String DESCRIPTION = "The user's calendar on this phone (every account the phone syncs)."
            + " Actions: \"list\" shows events (from: a date, default today; days: how many days, default 7;"
            + " query: only events containing these words); \"add\" creates one (title; start as"
            + " \"2026-12-15 14:00\", or \"2026-12-15\" for a whole day; end, or duration_minutes, default 60;"
            + " optional location, description, reminder_minutes before, calendar: the name of the calendar to"
            + " use); \"delete\" removes one (id, from a list); \"calendars\" names the calendars. Times are in the"
            + " phone's time zone; today's date is in the system prompt. Look before you add, so you do not"
            + " create an event that is already there, and tell the user what you added.";

    private static final String LOCAL_ACCOUNT = "Agentic Termux";

    private final Context context;
    private final ToolSpec spec;

    public AgentCalendarTool(Context context) {
        this.context = context.getApplicationContext();
        JsonObject props = new JsonObject();
        props.add("action", AgentPhone.action("list", "add", "delete", "calendars"));
        props.add("from", AgentPhone.text("First day to list, e.g. 2026-12-15, today, tomorrow."));
        props.add("days", AgentPhone.number("How many days to list (1 to 60)."));
        props.add("query", AgentPhone.text("Only list events containing these words."));
        props.add("title", AgentPhone.text("The event's title (add)."));
        props.add("start", AgentPhone.text("When it starts: 2026-12-15 14:00, or 2026-12-15 for a whole day (add)."));
        props.add("end", AgentPhone.text("When it ends, same format (add)."));
        props.add("duration_minutes", AgentPhone.number("Length in minutes when no end is given (add)."));
        props.add("location", AgentPhone.text("Where (add)."));
        props.add("description", AgentPhone.text("Notes (add)."));
        props.add("reminder_minutes", AgentPhone.number("Remind this many minutes before (add)."));
        props.add("calendar", AgentPhone.text("Name of the calendar to add to; default: the main one (add)."));
        props.add("id", AgentPhone.text("The event's id, from a list (delete)."));
        spec = new ToolSpec(NAME, DESCRIPTION, AgentPhone.params(props));
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    /** True for the actions that only look. */
    public static boolean readOnly(JsonObject args) {
        String action = AgentPhone.string(args, "action");
        return "list".equals(action) || "calendars".equals(action);
    }

    @Override
    public String execute(JsonObject args, ToolContext toolContext) {
        String action = AgentPhone.string(args, "action");
        boolean write = "add".equals(action) || "delete".equals(action);
        String[] needed = write
                ? new String[] {Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR}
                : new String[] {Manifest.permission.READ_CALENDAR};
        if (!AgentPhone.ensure(context, needed)) {
            return "Error: the app is not allowed to use the calendar. The user can allow it under Settings →"
                    + " Phone access (in the agent's settings). Tell them that; do not try another way.";
        }
        try {
            switch (action) {
                case "list":
                    return list(args);
                case "calendars":
                    return calendars();
                case "add":
                    return add(args);
                case "delete":
                    return delete(args);
                default:
                    return "Error: action must be \"list\", \"add\", \"delete\" or \"calendars\".";
            }
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        } catch (SecurityException e) {
            return "Error: the calendar could not be used: " + e.getMessage();
        }
    }

    private String list(JsonObject args) {
        String fromText = AgentPhone.string(args, "from");
        long from = AgentPhone.parseTime(fromText.isEmpty() ? "today" : fromText)[0];
        int days = Math.max(1, Math.min(60, AgentPhone.integer(args, "days", 7)));
        long to = from + days * 86_400_000L;
        String[] words = AgentConversationSearch.terms(AgentPhone.string(args, "query"));
        Uri.Builder uri = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(uri, from);
        ContentUris.appendId(uri, to);
        SimpleDateFormat day = new SimpleDateFormat("EEE yyyy-MM-dd", Locale.US);
        SimpleDateFormat time = new SimpleDateFormat("HH:mm", Locale.US);
        SimpleDateFormat utcDay = new SimpleDateFormat("EEE yyyy-MM-dd", Locale.US);
        utcDay.setTimeZone(TimeZone.getTimeZone("UTC"));
        StringBuilder sb = new StringBuilder();
        int count = 0;
        try (Cursor c = context.getContentResolver().query(uri.build(), new String[] {
                CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.CALENDAR_DISPLAY_NAME, CalendarContract.Instances.DESCRIPTION},
                null, null, CalendarContract.Instances.BEGIN + " ASC")) {
            while (c != null && c.moveToNext() && count < 80) {
                String title = c.getString(1) == null ? "(no title)" : c.getString(1);
                String location = c.getString(5) == null ? "" : c.getString(5);
                String description = c.getString(7) == null ? "" : c.getString(7).trim();
                String haystack = AgentConversationSearch.fold(title + " " + location + " " + description);
                boolean matches = true;
                for (String w : words) {
                    matches &= haystack.contains(w);
                }
                if (!matches) {
                    continue;
                }
                count++;
                boolean allDay = c.getInt(4) != 0;
                // Whole-day events are stored as UTC midnights.
                sb.append("- ").append(allDay ? utcDay.format(new Date(c.getLong(2))) + " all day"
                        : day.format(new Date(c.getLong(2))) + " " + time.format(new Date(c.getLong(2))) + "-"
                        + time.format(new Date(c.getLong(3))));
                sb.append(": ").append(title);
                if (!location.isEmpty()) {
                    sb.append(" @ ").append(location);
                }
                sb.append(" [").append(c.getString(6)).append(", id ").append(c.getLong(0)).append("]");
                if (!description.isEmpty()) {
                    sb.append("\n  ").append(description.length() > 200 ? description.substring(0, 200) + "…"
                            : description.replace("\n", "\n  "));
                }
                sb.append('\n');
            }
        }
        String range = day.format(new Date(from)) + " to " + day.format(new Date(to - 1));
        return count == 0 ? "No events from " + range + (words.length > 0 ? " containing those words." : ".")
                : "Events from " + range + ":\n" + sb.toString().trim();
    }

    private String calendars() {
        StringBuilder sb = new StringBuilder();
        try (Cursor c = context.getContentResolver().query(CalendarContract.Calendars.CONTENT_URI, new String[] {
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.ACCOUNT_NAME,
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.IS_PRIMARY}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                sb.append("- ").append(c.getString(0)).append(" (").append(c.getString(1)).append(")")
                        .append(c.getInt(2) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR ? "" : ", read only")
                        .append(c.getInt(3) != 0 ? ", main" : "").append('\n');
            }
        }
        return sb.length() == 0 ? "The phone has no calendars yet. Adding an event creates one on the phone."
                : "Calendars:\n" + sb.toString().trim();
    }

    private String add(JsonObject args) {
        String title = AgentPhone.string(args, "title").trim();
        if (title.isEmpty()) {
            throw new IllegalArgumentException("the event needs a title.");
        }
        long[] start = AgentPhone.parseTime(AgentPhone.string(args, "start"));
        boolean allDay = start[1] == 0;
        String endText = AgentPhone.string(args, "end");
        long begin = start[0];
        long end;
        String zone = TimeZone.getDefault().getID();
        if (allDay) {
            // Stored as UTC midnights, the end being the morning after the last day.
            long offset = TimeZone.getDefault().getOffset(begin);
            begin = begin + offset;
            long last = endText.isEmpty() ? begin : AgentPhone.parseTime(endText)[0] + offset;
            end = Math.max(begin, last) + 86_400_000L;
            zone = "UTC";
        } else {
            end = endText.isEmpty() ? begin + Math.max(1, AgentPhone.integer(args, "duration_minutes", 60)) * 60_000L
                    : AgentPhone.parseTime(endText)[0];
            if (end <= begin) {
                throw new IllegalArgumentException("the end has to be after the start.");
            }
        }
        long[] calendar = writableCalendar(AgentPhone.string(args, "calendar"));
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(CalendarContract.Events.CALENDAR_ID, calendar[0]);
        values.put(CalendarContract.Events.TITLE, title);
        values.put(CalendarContract.Events.DTSTART, begin);
        values.put(CalendarContract.Events.DTEND, end);
        values.put(CalendarContract.Events.ALL_DAY, allDay ? 1 : 0);
        values.put(CalendarContract.Events.EVENT_TIMEZONE, zone);
        if (!AgentPhone.string(args, "location").isEmpty()) {
            values.put(CalendarContract.Events.EVENT_LOCATION, AgentPhone.string(args, "location"));
        }
        if (!AgentPhone.string(args, "description").isEmpty()) {
            values.put(CalendarContract.Events.DESCRIPTION, AgentPhone.string(args, "description"));
        }
        int reminder = AgentPhone.integer(args, "reminder_minutes", -1);
        values.put(CalendarContract.Events.HAS_ALARM, reminder >= 0 ? 1 : 0);
        Uri created = resolver.insert(CalendarContract.Events.CONTENT_URI, values);
        if (created == null) {
            return "Error: the calendar did not take the event.";
        }
        long id = ContentUris.parseId(created);
        if (reminder >= 0) {
            ContentValues r = new ContentValues();
            r.put(CalendarContract.Reminders.EVENT_ID, id);
            r.put(CalendarContract.Reminders.MINUTES, reminder);
            r.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
            resolver.insert(CalendarContract.Reminders.CONTENT_URI, r);
        }
        SimpleDateFormat f = new SimpleDateFormat(allDay ? "EEE yyyy-MM-dd" : "EEE yyyy-MM-dd HH:mm", Locale.US);
        return "Added \"" + title + "\" on " + f.format(new Date(start[0])) + (allDay ? " (all day)" : "")
                + " to the calendar \"" + calendarName(calendar[0]) + "\" (id " + id + ")"
                + (reminder >= 0 ? ", with a reminder " + reminder + " minutes before." : ".");
    }

    private String delete(JsonObject args) {
        long id;
        try {
            id = Long.parseLong(AgentPhone.string(args, "id").trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("give the event's id, the number shown by a list.");
        }
        String title = null;
        Uri uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id);
        try (Cursor c = context.getContentResolver().query(uri, new String[] {CalendarContract.Events.TITLE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                title = c.getString(0);
            }
        }
        if (title == null || context.getContentResolver().delete(uri, null, null) == 0) {
            return "Error: there is no event with id " + id + ".";
        }
        return "Deleted \"" + title + "\" (every occurrence, if it repeats).";
    }

    private String calendarName(long id) {
        try (Cursor c = context.getContentResolver().query(ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, id),
                new String[] {CalendarContract.Calendars.CALENDAR_DISPLAY_NAME}, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) : "";
        }
    }

    /** {id} of the calendar to write to: the named one, else the main one, else one made on the phone. */
    private long[] writableCalendar(String wanted) {
        long first = -1, primary = -1, named = -1;
        StringBuilder names = new StringBuilder();
        try (Cursor c = context.getContentResolver().query(CalendarContract.Calendars.CONTENT_URI, new String[] {
                CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.IS_PRIMARY},
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL + " >= " + CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR,
                null, CalendarContract.Calendars._ID + " ASC")) {
            while (c != null && c.moveToNext()) {
                String name = c.getString(1) == null ? "" : c.getString(1);
                names.append(names.length() == 0 ? "" : ", ").append(name);
                if (first < 0) {
                    first = c.getLong(0);
                }
                if (primary < 0 && c.getInt(2) != 0) {
                    primary = c.getLong(0);
                }
                if (named < 0 && !wanted.trim().isEmpty() && name.equalsIgnoreCase(wanted.trim())) {
                    named = c.getLong(0);
                }
            }
        }
        if (!wanted.trim().isEmpty() && named < 0) {
            throw new IllegalArgumentException("there is no calendar named \"" + wanted.trim() + "\" that can be written to."
                    + (names.length() > 0 ? " Available: " + names + "." : ""));
        }
        if (named >= 0 || primary >= 0 || first >= 0) {
            return new long[] {named >= 0 ? named : primary >= 0 ? primary : first};
        }
        // No account on the phone has a calendar: keep one on the phone itself.
        Uri asSync = CalendarContract.Calendars.CONTENT_URI.buildUpon()
                .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, LOCAL_ACCOUNT)
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build();
        ContentValues v = new ContentValues();
        v.put(CalendarContract.Calendars.ACCOUNT_NAME, LOCAL_ACCOUNT);
        v.put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL);
        v.put(CalendarContract.Calendars.NAME, "agent");
        v.put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "On this phone");
        v.put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFF4A6CF7);
        v.put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER);
        v.put(CalendarContract.Calendars.OWNER_ACCOUNT, LOCAL_ACCOUNT);
        v.put(CalendarContract.Calendars.VISIBLE, 1);
        v.put(CalendarContract.Calendars.SYNC_EVENTS, 1);
        v.put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().getID());
        Uri created = context.getContentResolver().insert(asSync, v);
        if (created == null) {
            throw new IllegalArgumentException("the phone has no calendar and one could not be created.");
        }
        return new long[] {ContentUris.parseId(created)};
    }
}
