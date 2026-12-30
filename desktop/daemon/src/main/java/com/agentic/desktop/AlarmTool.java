package com.agentic.desktop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Alarms and timers that ring also when the app is closed: a systemd timer for each. */
final class AlarmTool implements Tool {

    static final String NAME = "alarm";
    static final String PREFIX = "agentic-alarm-";

    private static final String DESCRIPTION = "Set an alarm or a timer on this computer, which rings out loud until the"
            + " user stops it. Use it when the user asks to be woken or for a"
            + " timer. Actions: \"set_alarm\" (hour 0-23, minute, optional label, optional days: any of mon, tue,"
            + " wed, thu, fri, sat, sun to repeat weekly; without days it rings once, the next time that hour"
            + " comes); \"set_timer\" (seconds, optional label); \"show\" lists what is set, with ids; \"cancel\""
            + " removes one (id). For a"
            + " reminder with a message, or anything that needs you to check something first, use a routine"
            + " instead. The computer has to be on and awake for it to ring.";
    private static final List<String> DAYS = List.of("sun", "mon", "tue", "wed", "thu", "fri", "sat");

    private final Wake wake;
    private final ToolSpec spec;

    AlarmTool(Wake wake) {
        this.wake = wake;
        JsonObject props = new JsonObject();
        props.add("action", Args.action("set_alarm", "set_timer", "show", "cancel"));
        props.add("hour", Args.number("Hour of the day, 0 to 23 (set_alarm)."));
        props.add("minute", Args.number("Minute, 0 to 59 (set_alarm)."));
        JsonObject days = new JsonObject();
        days.addProperty("type", "array");
        days.addProperty("description", "Days to repeat on, e.g. [\"mon\",\"wed\"] (set_alarm).");
        JsonObject item = new JsonObject();
        item.addProperty("type", "string");
        days.add("items", item);
        props.add("days", days);
        props.add("seconds", Args.number("Length of the timer in seconds (set_timer)."));
        props.add("label", Args.text("What it is for, shown when it rings."));
        props.add("id", Args.text("Which one, from \"show\" (cancel)."));
        spec = new ToolSpec(NAME, DESCRIPTION, Args.params(props));
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) {
        String label = Args.string(args, "label").replaceAll("\\s+", " ").trim();
        String named = label.isEmpty() ? "" : " (\"" + label + "\")";
        try {
            switch (Args.string(args, "action")) {
                case "set_alarm" -> {
                    int hour = Args.integer(args, "hour", -1);
                    int minute = Args.integer(args, "minute", 0);
                    if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
                        return "Error: give the hour (0 to 23) and the minute (0 to 59).";
                    }
                    List<String> days = new ArrayList<>();
                    if (args.has("days") && args.get("days").isJsonArray()) {
                        for (JsonElement e : args.getAsJsonArray("days")) {
                            String day = e.getAsString().trim().toLowerCase(Locale.ROOT);
                            DAYS.stream().filter(d -> day.startsWith(d) && !days.contains(d)).forEach(days::add);
                        }
                    }
                    String time = String.format(Locale.US, "%02d:%02d", hour, minute);
                    String when;
                    if (days.isEmpty()) {
                        java.time.LocalDateTime at = java.time.LocalDate.now().atTime(hour, minute);
                        if (!at.isAfter(java.time.LocalDateTime.now())) {
                            at = at.plusDays(1);
                        }
                        when = at.toLocalDate() + " " + time + ":00";
                    } else {
                        when = String.join(",", days.stream().map(d -> d.substring(0, 1).toUpperCase(Locale.ROOT) + d.substring(1)).toList())
                                + " *-*-* " + time + ":00";
                    }
                    String id = plan("Alarm " + time, label, when, days.isEmpty());
                    return "Alarm set for " + time + (days.isEmpty() ? " (once)" : " every " + String.join(", ", days)) + named
                            + ", id " + id + ".";
                }
                case "set_timer" -> {
                    int seconds = Args.integer(args, "seconds", 0);
                    if (seconds < 1 || seconds > 86_400) {
                        return "Error: give the timer's length in seconds (1 to 86400).";
                    }
                    String length = ((seconds >= 60 ? seconds / 60 + " min " : "") + (seconds % 60 > 0 ? seconds % 60 + " s" : "")).trim();
                    // A moment that has passed when systemd reads it would never come.
                    String id = plan("Timer " + length, label, Wake.at(System.currentTimeMillis() + Math.max(3, seconds) * 1000L), true);
                    return "Timer started for " + length + named + ", id " + id + ".";
                }
                case "show" -> {
                    JsonArray all = wake.list(PREFIX);
                    StringBuilder sb = new StringBuilder();
                    for (JsonElement e : all) {
                        JsonObject o = e.getAsJsonObject();
                        sb.append("- ").append(Args.string(o, "title")).append(" · ").append(Args.string(o, "when"))
                                .append(" · id ").append(Args.string(o, "id")).append('\n');
                    }
                    return sb.isEmpty() ? "No alarms or timers are set." : "Alarms and timers:\n" + sb.toString().trim();
                }
                case "cancel" -> {
                    String id = Args.string(args, "id").trim();
                    if (!cancel(wake, id)) {
                        return "Error: there is no alarm with id \"" + id + "\". See them with action \"show\".";
                    }
                    return "Removed.";
                }
                default -> {
                    return "Error: action must be \"set_alarm\", \"set_timer\", \"show\" or \"cancel\".";
                }
            }
        } catch (IOException e) {
            return "Error: the alarm could not be changed: " + e.getMessage();
        }
    }

    static boolean cancel(Wake wake, String id) throws IOException {
        for (JsonElement e : wake.list(PREFIX)) {
            if (Args.string(e.getAsJsonObject(), "id").equals(id)) {
                wake.cancel(PREFIX + id);
                return true;
            }
        }
        return false;
    }

    private String plan(String title, String label, String when, boolean once) throws IOException {
        String id = UUID.randomUUID().toString().substring(0, 6);
        List<String> command = new ArrayList<>(List.of("/usr/bin/env", "python3", "-I", Helper.file("ring.py").toAbsolutePath().toString(),
                PREFIX + id, once ? "yes" : "no", title));
        if (!label.isEmpty()) {
            command.add(label);
        }
        wake.plan(PREFIX + id, title + (label.isEmpty() ? "" : ": " + label), when, false, command);
        return id;
    }
}
