package com.termux.app;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.provider.AlarmClock;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.util.ArrayList;
import java.util.Calendar;

/** Sets alarms and timers in the phone's clock app. */
public final class AgentAlarmTool implements Tool {

    public static final String NAME = "alarm";

    private static final String DESCRIPTION = "Set an alarm or a timer in the phone's clock app, which rings out loud"
            + " even when the phone is silent for notifications. Use it when the user asks to be woken or for a"
            + " timer. Actions: \"set_alarm\" (hour 0-23, minute, optional label, optional days: any of mon, tue,"
            + " wed, thu, fri, sat, sun to repeat weekly; without days it rings once, the next time that hour"
            + " comes); \"set_timer\" (seconds, optional label); \"show\" opens the clock's alarm list. For a"
            + " reminder with a message, or anything that needs you to check something first, use a routine"
            + " instead. Works only while the user has the app open.";

    private static final String[] DAY_NAMES = {"sun", "mon", "tue", "wed", "thu", "fri", "sat"};

    private final Context context;
    private final ToolSpec spec;

    public AgentAlarmTool(Context context) {
        this.context = context.getApplicationContext();
        JsonObject props = new JsonObject();
        props.add("action", AgentPhone.action("set_alarm", "set_timer", "show"));
        props.add("hour", AgentPhone.number("Hour of the day, 0 to 23 (set_alarm)."));
        props.add("minute", AgentPhone.number("Minute, 0 to 59 (set_alarm)."));
        JsonObject days = new JsonObject();
        days.addProperty("type", "array");
        days.addProperty("description", "Days to repeat on, e.g. [\"mon\",\"wed\"] (set_alarm).");
        JsonObject item = new JsonObject();
        item.addProperty("type", "string");
        days.add("items", item);
        props.add("days", days);
        props.add("seconds", AgentPhone.number("Length of the timer in seconds (set_timer)."));
        props.add("label", AgentPhone.text("What it is for, shown when it rings."));
        spec = new ToolSpec(NAME, DESCRIPTION, AgentPhone.params(props));
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext toolContext) {
        String action = AgentPhone.string(args, "action");
        String label = AgentPhone.string(args, "label").trim();
        Intent intent;
        String done;
        if ("set_alarm".equals(action)) {
            int hour = AgentPhone.integer(args, "hour", -1);
            int minute = AgentPhone.integer(args, "minute", 0);
            if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
                return "Error: give the hour (0 to 23) and the minute (0 to 59).";
            }
            intent = new Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
            ArrayList<Integer> days = new ArrayList<>();
            StringBuilder dayNames = new StringBuilder();
            if (args.has("days") && args.get("days").isJsonArray()) {
                JsonArray array = args.getAsJsonArray("days");
                for (int i = 0; i < array.size(); i++) {
                    String d = array.get(i).getAsString().trim().toLowerCase(java.util.Locale.ROOT);
                    for (int k = 0; k < 7; k++) {
                        if (d.startsWith(DAY_NAMES[k]) && !days.contains(Calendar.SUNDAY + k)) {
                            days.add(Calendar.SUNDAY + k);
                            dayNames.append(dayNames.length() == 0 ? "" : ", ").append(DAY_NAMES[k]);
                        }
                    }
                }
            }
            if (!days.isEmpty()) {
                intent.putExtra(AlarmClock.EXTRA_DAYS, days);
            }
            done = String.format(java.util.Locale.US, "Alarm set for %02d:%02d", hour, minute)
                    + (days.isEmpty() ? " (once)" : " every " + dayNames);
        } else if ("set_timer".equals(action)) {
            int seconds = AgentPhone.integer(args, "seconds", 0);
            if (seconds < 1 || seconds > 86_400) {
                return "Error: give the timer's length in seconds (1 to 86400).";
            }
            intent = new Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
            done = "Timer started for " + (seconds >= 60 ? seconds / 60 + " min " : "") + (seconds % 60 > 0 ? seconds % 60 + " s" : "");
            done = done.trim();
        } else if ("show".equals(action)) {
            intent = new Intent(AlarmClock.ACTION_SHOW_ALARMS);
            done = "Opened the clock's alarm list";
        } else {
            return "Error: action must be \"set_alarm\", \"set_timer\" or \"show\".";
        }
        if (!label.isEmpty()) {
            intent.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            return "Error: this phone has no clock app that takes alarms.";
        } catch (RuntimeException e) {
            return "Error: the clock app could not be reached: " + e.getMessage();
        }
        return done + (label.isEmpty() ? "" : " (\"" + label + "\")") + " in the phone's clock app."
                + " This cannot be confirmed from here: if the agent's screen was not open, Android may have blocked it.";
    }
}
