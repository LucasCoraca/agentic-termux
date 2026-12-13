package com.termux.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.content.ContextCompat;

import com.termux.agent.core.memory.MemoryStore;
import com.termux.agent.core.routine.Routine;
import com.termux.agent.core.routine.RoutineStore;

import java.io.File;
import java.util.List;

/**
 * What makes the agent more than something that answers: its memory between conversations and
 * the routines it runs on a schedule. Both live in {@code ~/.agent}, next to the skills.
 *
 * <p>Routines are started by an alarm set for the earliest one due. The alarm wakes
 * {@link Receiver}, which hands every due routine to {@link AgentService} and sets the alarm for
 * the next one.
 */
public final class AgentAssistant {

    /** Off: nothing is remembered between conversations. */
    public static final String PREF_MEMORY = "memory";
    private static final String ACTION_ALARM = "com.termux.agent.ROUTINE_ALARM";
    /** A run that was due while the phone was off still happens if it is noticed this soon after. */
    private static final long CATCH_UP_MILLIS = 12 * 3_600_000L;

    private static MemoryStore sMemory;
    private static RoutineStore sRoutines;

    private AgentAssistant() {
    }

    public static synchronized MemoryStore memory(Context context) {
        if (sMemory == null) {
            sMemory = new MemoryStore(new File(new File(AgentExtensions.home(context), ".agent"), "memory"));
        }
        return sMemory;
    }

    public static boolean memoryEnabled(Context context) {
        return AgentPrefs.get(context).getBoolean(PREF_MEMORY, true);
    }

    public static synchronized RoutineStore routines(Context context) {
        if (sRoutines == null) {
            final Context app = context.getApplicationContext();
            sRoutines = new RoutineStore(new File(new File(AgentExtensions.home(app), ".agent"), "routines.json"));
            sRoutines.setOnChange(() -> schedule(app));
        }
        return sRoutines;
    }

    /** Sets the alarm for the earliest routine due, or cancels it when none is planned. */
    public static void schedule(Context context) {
        Context app = context.getApplicationContext();
        AlarmManager alarms = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null) {
            return;
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent alarm = PendingIntent.getBroadcast(app, 0,
                new Intent(app, Receiver.class).setAction(ACTION_ALARM), flags);
        long earliest = 0;
        for (Routine r : routines(app).list()) {
            if (r.enabled && r.nextRunAt > 0 && (earliest == 0 || r.nextRunAt < earliest)) {
                earliest = r.nextRunAt;
            }
        }
        alarms.cancel(alarm);
        if (earliest == 0) {
            return;
        }
        long when = Math.max(earliest, System.currentTimeMillis() + 1000);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // Also fires while the phone dozes; without it a 7:00 briefing arrives when the screen goes on.
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, alarm);
            } else {
                alarms.setExact(AlarmManager.RTC_WAKEUP, when, alarm);
            }
        } catch (SecurityException e) {
            // Exact alarms were turned off for the app: a few minutes late is better than never.
            alarms.set(AlarmManager.RTC_WAKEUP, when, alarm);
        }
    }

    /** Starts every routine whose time has come and plans the next alarm. */
    static void runDue(Context context) {
        long now = System.currentTimeMillis();
        RoutineStore store = routines(context);
        List<Routine> all = store.list();
        for (Routine r : all) {
            if (!r.enabled || r.nextRunAt <= 0 || r.nextRunAt > now) {
                continue;
            }
            if (now - r.nextRunAt > CATCH_UP_MILLIS) {
                // Long overdue (the phone was off for a day): skip to the next time instead.
                try {
                    store.setEnabled(r.id, true, now);
                } catch (java.io.IOException | IllegalArgumentException e) {
                    android.util.Log.w("AgentAssistant", "could not replan " + r.name, e);
                }
                continue;
            }
            run(context, r.id);
        }
        schedule(context);
    }

    /** Runs a routine now, whatever its schedule says. */
    public static void run(Context context, String routineId) {
        Context app = context.getApplicationContext();
        ContextCompat.startForegroundService(app,
                new Intent(app, AgentService.class).putExtra(AgentService.EXTRA_ROUTINE_ID, routineId));
    }

    /** The alarm, and the moments alarms are lost: a restart and an app update. */
    public static final class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (ACTION_ALARM.equals(action) || Intent.ACTION_BOOT_COMPLETED.equals(action)
                    || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                final PendingResult pending = goAsync();
                new Thread(() -> {
                    try {
                        runDue(context);
                    } catch (RuntimeException e) {
                        android.util.Log.w("AgentAssistant", "routines not started", e);
                    } finally {
                        pending.finish();
                    }
                }, "agent-routines").start();
            }
        }
    }
}
