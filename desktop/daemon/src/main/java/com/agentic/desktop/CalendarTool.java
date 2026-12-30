package com.agentic.desktop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The computer's calendar: what is coming up, and adding or removing events. */
final class CalendarTool implements Tool {

    static final String NAME = "calendar";

    private static final String DESCRIPTION = "The user's calendar on this computer (every account it syncs)."
            + " Actions: \"list\" shows events (from: a date, default today; days: how many days, default 7;"
            + " query: only events containing these words); \"add\" creates one (title; start as"
            + " \"2026-12-15 14:00\", or \"2026-12-15\" for a whole day; end, or duration_minutes, default 60;"
            + " optional location, description, reminder_minutes before, calendar: the name of the calendar to"
            + " use); \"delete\" removes one (id, from a list); \"calendars\" names the calendars. Times are in the"
            + " computer's time zone; today's date is in the system prompt. Look before you add, so you do not"
            + " create an event that is already there, and tell the user what you added.";
    private static final int MOST = 80;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd", Locale.US);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.US);
    private static final Pattern DATE_TIME = Pattern.compile(
            "(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ tT]+(\\d{1,2}):(\\d{2}))?.*");
    private static final Pattern DAY_TIME = Pattern.compile("(today|tomorrow)(?:\\s+(?:at\\s+)?(\\d{1,2}):(\\d{2}))?");

    private final BooleanSupplier access;
    private final ToolSpec spec;

    /** @param access whether the user allows it; may ask them */
    CalendarTool(BooleanSupplier access) {
        this.access = access;
        JsonObject props = new JsonObject();
        props.add("action", Args.action("list", "add", "delete", "calendars"));
        props.add("from", Args.text("First day to list, e.g. 2026-12-15, today, tomorrow."));
        props.add("days", Args.number("How many days to list (1 to 60)."));
        props.add("query", Args.text("Only list events containing these words."));
        props.add("title", Args.text("The event's title (add)."));
        props.add("start", Args.text("When it starts: 2026-12-15 14:00, or 2026-12-15 for a whole day (add)."));
        props.add("end", Args.text("When it ends, same format (add)."));
        props.add("duration_minutes", Args.number("Length in minutes when no end is given (add)."));
        props.add("location", Args.text("Where (add)."));
        props.add("description", Args.text("Notes (add)."));
        props.add("reminder_minutes", Args.number("Remind this many minutes before (add)."));
        props.add("calendar", Args.text("Name of the calendar to add to; default: the main one (add)."));
        props.add("id", Args.text("The event's id, from a list (delete)."));
        spec = new ToolSpec(NAME, DESCRIPTION, Args.params(props));
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    /** True for the actions that only look. */
    static boolean readOnly(String tool, JsonObject args) {
        String action = Args.string(args, "action");
        return NAME.equals(tool) && ("list".equals(action) || "calendars".equals(action));
    }

    @Override
    public String execute(JsonObject args, ToolContext context) {
        if (!access.getAsBoolean()) {
            return "Error: the app is not allowed to use the calendar. The user can allow it under Settings →"
                    + " Computer access (in the agent's settings). Tell them that; do not try another way.";
        }
        try {
            return switch (Args.string(args, "action")) {
                case "list" -> list(args);
                case "calendars" -> calendars();
                case "add" -> add(args);
                case "delete" -> delete(args);
                default -> "Error: action must be \"list\", \"add\", \"delete\" or \"calendars\".";
            };
        } catch (IllegalArgumentException | IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    private static JsonObject ask(String op, JsonObject request) throws IOException {
        request.addProperty("op", op);
        return Helper.call("events.py", request, 90);
    }

    private static LocalDateTime local(JsonObject event, String key) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(event.get(key).getAsLong()), ZoneId.systemDefault());
    }

    private static long seconds(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toEpochSecond();
    }

    private String list(JsonObject args) throws IOException {
        String text = Args.string(args, "from");
        LocalDateTime from = parse(text.isEmpty() ? "today" : text).time;
        LocalDateTime to = from.plusDays(Math.max(1, Math.min(60, Args.integer(args, "days", 7))));
        String[] words = Args.words(Args.string(args, "query"));
        JsonObject request = new JsonObject();
        request.addProperty("start", seconds(from));
        request.addProperty("end", seconds(to));
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (JsonElement element : ask("list", request).getAsJsonArray("events")) {
            JsonObject e = element.getAsJsonObject();
            String title = Args.string(e, "title").isEmpty() ? "(no title)" : Args.string(e, "title");
            String location = Args.string(e, "location");
            String description = Args.string(e, "description");
            if (count == MOST || !Args.contains(title + " " + location + " " + description, words)) {
                continue;
            }
            count++;
            LocalDateTime start = local(e, "start");
            LocalDateTime end = local(e, "end");
            sb.append("- ").append(DAY.format(start));
            if (e.get("allDay").getAsBoolean()) {
                LocalDate last = end.toLocalDate().minusDays(1);
                sb.append(last.isAfter(start.toLocalDate()) ? " to " + DAY.format(last) : "").append(" all day");
            } else {
                sb.append(' ').append(TIME.format(start)).append('-')
                        .append(end.toLocalDate().equals(start.toLocalDate()) ? "" : DAY.format(end) + " ").append(TIME.format(end));
            }
            sb.append(": ").append(title);
            if (!location.isEmpty()) {
                sb.append(" @ ").append(location);
            }
            sb.append(" [").append(Args.string(e, "calendar")).append(", id ").append(Args.string(e, "id")).append("]");
            if (!description.isEmpty()) {
                sb.append("\n  ").append((description.length() > 200 ? description.substring(0, 200) + "…" : description)
                        .replace("\n", "\n  "));
            }
            sb.append('\n');
        }
        String range = DAY.format(from) + " to " + DAY.format(to.minusSeconds(1));
        return count == 0 ? "No events from " + range + (words.length > 0 ? " containing those words." : ".")
                : "Events from " + range + ":\n" + sb.toString().trim();
    }

    private String calendars() throws IOException {
        JsonArray all = ask("calendars", new JsonObject()).getAsJsonArray("calendars");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < all.size(); i++) {
            JsonObject c = all.get(i).getAsJsonObject();
            String account = Args.string(c, "account");
            sb.append("- ").append(Args.string(c, "name")).append(account.isEmpty() ? "" : " (" + account + ")")
                    .append(c.get("writable").getAsBoolean() ? "" : ", read only").append(i == 0 ? ", main" : "").append('\n');
        }
        return sb.isEmpty() ? "The computer has no calendars yet." : "Calendars:\n" + sb.toString().trim();
    }

    private String add(JsonObject args) throws IOException {
        String title = Args.string(args, "title").trim();
        if (title.isEmpty()) {
            throw new IllegalArgumentException("the event needs a title.");
        }
        Moment start = parse(Args.string(args, "start"));
        boolean allDay = !start.timed;
        String endText = Args.string(args, "end");
        LocalDateTime end;
        if (allDay) {
            // The end is the morning after the last day.
            LocalDateTime last = endText.isEmpty() ? start.time : parse(endText).time.toLocalDate().atStartOfDay();
            end = (last.isAfter(start.time) ? last : start.time).plusDays(1);
        } else {
            end = endText.isEmpty() ? start.time.plusMinutes(Math.max(1, Args.integer(args, "duration_minutes", 60)))
                    : parse(endText).time;
            if (!end.isAfter(start.time)) {
                throw new IllegalArgumentException("the end has to be after the start.");
            }
        }
        int reminder = Args.integer(args, "reminder_minutes", -1);
        JsonObject request = new JsonObject();
        request.addProperty("title", title);
        request.addProperty("start", seconds(start.time));
        request.addProperty("end", seconds(end));
        request.addProperty("allDay", allDay);
        request.addProperty("location", Args.string(args, "location"));
        request.addProperty("description", Args.string(args, "description"));
        request.addProperty("calendar", Args.string(args, "calendar"));
        request.addProperty("reminder", reminder);
        JsonObject made = ask("add", request);
        return "Added \"" + title + "\" on " + DAY.format(start.time) + (allDay ? " (all day)" : " " + TIME.format(start.time))
                + " to the calendar \"" + Args.string(made, "calendar") + "\" (id " + Args.string(made, "id") + ")"
                + (reminder >= 0 ? ", with a reminder " + reminder + " minutes before." : ".");
    }

    private String delete(JsonObject args) throws IOException {
        String id = Args.string(args, "id").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("give the event's id, shown by a list.");
        }
        JsonObject request = new JsonObject();
        request.addProperty("id", id);
        return "Deleted \"" + Args.string(ask("delete", request), "title") + "\" (every occurrence, if it repeats).";
    }

    /** @param timed whether a time of day was given */
    private record Moment(LocalDateTime time, boolean timed) {
    }

    /** Reads "2026-12-15 14:00", "2026-12-15", "today", "tomorrow 09:30". */
    private static Moment parse(String text) {
        String s = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        try {
            Matcher m = DAY_TIME.matcher(s);
            LocalDate day;
            int at;
            if (m.matches()) {
                day = LocalDate.now().plusDays(m.group(1).equals("tomorrow") ? 1 : 0);
                at = 2;
            } else {
                m = DATE_TIME.matcher(s);
                if (!m.matches()) {
                    throw new IllegalArgumentException("\"" + text + "\" is not a date. Write it as 2026-12-15 14:00"
                            + " (or 2026-12-15, today, tomorrow 09:30).");
                }
                day = LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
                at = 4;
            }
            boolean timed = m.group(at) != null;
            return new Moment(day.atTime(timed ? LocalTime.of(Integer.parseInt(m.group(at)), Integer.parseInt(m.group(at + 1)))
                    : LocalTime.MIDNIGHT), timed);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("\"" + text + "\" is not a real date or time.");
        }
    }
}
