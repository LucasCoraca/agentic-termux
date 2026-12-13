package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.termux.agent.core.memory.MemoryStore;
import com.termux.agent.core.memory.MemoryTool;
import com.termux.agent.core.routine.Routine;
import com.termux.agent.core.routine.RoutineStore;
import com.termux.agent.core.routine.RoutinesTool;
import com.termux.agent.core.routine.Schedule;
import com.termux.agent.core.skill.Skill;
import com.termux.agent.core.skill.SkillLoader;
import com.termux.agent.core.skill.SkillManageTool;
import com.termux.agent.core.tool.ToolContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;

/** Memory, schedules, routines and self-written skills. */
class AssistantTest {

    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    private static long at(int year, int month, int day, int hour, int minute) {
        Calendar c = Calendar.getInstance(UTC);
        c.clear();
        c.set(year, month - 1, day, hour, minute, 0);
        return c.getTimeInMillis();
    }

    private static JsonObject args(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            o.addProperty(pairs[i], pairs[i + 1]);
        }
        return o;
    }

    private static final ToolContext CONTEXT = new ToolContext(".", null);

    // ---- memory ----

    @Test
    void memoryKeepsEntriesAcrossInstances(@TempDir File dir) throws Exception {
        MemoryStore store = new MemoryStore(dir);
        store.add(MemoryStore.USER, "Name is Lucas");
        store.add(MemoryStore.USER, "Name is Lucas"); // again: no duplicate
        store.add(MemoryStore.NOTES, "pkg needs `pkg update` first on this phone");
        MemoryStore again = new MemoryStore(dir);
        assertEquals(Collections.singletonList("Name is Lucas"), again.entries(MemoryStore.USER));
        assertTrue(again.promptSection(true).contains("Name is Lucas"));
        assertTrue(again.promptSection(true).contains("pkg update"));
        assertTrue(again.promptSection(true).contains("memory tool"));
        assertFalse(again.promptSection(false).contains("memory tool"));
    }

    @Test
    void memoryReplaceAndRemoveNeedOneMatch(@TempDir File dir) throws Exception {
        MemoryStore store = new MemoryStore(dir);
        store.add(MemoryStore.USER, "Likes short answers");
        store.add(MemoryStore.USER, "Likes tea, not coffee");
        assertThrows(IllegalArgumentException.class, () -> store.replace(MemoryStore.USER, "Likes", "x"));
        assertThrows(IllegalArgumentException.class, () -> store.remove(MemoryStore.USER, "nothing like this"));
        store.replace(MemoryStore.USER, "tea", "Likes coffee now");
        store.remove(MemoryStore.USER, "short answers");
        assertEquals(Collections.singletonList("Likes coffee now"), store.entries(MemoryStore.USER));
    }

    @Test
    void memoryRefusesWhatDoesNotFit(@TempDir File dir) throws Exception {
        MemoryStore store = new MemoryStore(dir);
        StringBuilder entry = new StringBuilder();
        for (int i = 0; i < 45; i++) {
            entry.append("0123456789");
        }
        store.add(MemoryStore.USER, "a " + entry);
        store.add(MemoryStore.USER, "b " + entry);
        store.add(MemoryStore.USER, "c " + entry);
        IllegalArgumentException full = assertThrows(IllegalArgumentException.class,
                () -> store.add(MemoryStore.USER, "d " + entry));
        assertTrue(full.getMessage().contains("make room"), full.getMessage());
        assertEquals(3, store.entries(MemoryStore.USER).size());
        assertThrows(IllegalArgumentException.class, () -> store.add(MemoryStore.NOTES, entry.toString() + entry));
    }

    @Test
    void memoryToolReportsStateAndErrors(@TempDir File dir) throws Exception {
        MemoryStore store = new MemoryStore(dir);
        MemoryTool tool = new MemoryTool(store);
        String saved = tool.execute(args("action", "add", "target", "user", "content", "Works as an engineer"), CONTEXT);
        assertTrue(saved.startsWith("Saved."), saved);
        assertTrue(saved.contains("Works as an engineer"), saved);
        String missing = tool.execute(args("action", "remove", "target", "user", "old_text", "pilot"), CONTEXT);
        assertTrue(missing.startsWith("Error:"), missing);
        assertTrue(tool.execute(args("action", "add", "target", "elsewhere", "content", "x"), CONTEXT).startsWith("Error:"));
        tool.execute(args("action", "replace", "target", "user", "old_text", "engineer", "content", "Works as a designer"), CONTEXT);
        assertEquals(Collections.singletonList("Works as a designer"), store.entries(MemoryStore.USER));
    }

    // ---- schedules ----

    @Test
    void relativeAndDatedSchedulesRunOnce() {
        long now = at(2026, 12, 14, 10, 0); // a Monday
        Schedule in = Schedule.parse("in 30m", now, UTC);
        assertTrue(in.once());
        assertEquals(at(2026, 12, 14, 10, 30), in.next(now));
        assertEquals(-1, in.next(at(2026, 12, 14, 10, 30)));
        assertEquals(at(2026, 12, 15, 9, 0), Schedule.parse("tomorrow at 9am", now, UTC).next(now));
        assertEquals(at(2026, 12, 14, 18, 30), Schedule.parse("today at 18:30", now, UTC).next(now));
        assertEquals(at(2026, 12, 25, 9, 0), Schedule.parse("2026-12-25 09:00", now, UTC).next(now));
        assertEquals(at(2026, 12, 25, 21, 5), Schedule.parse("2026-12-25T21:05", now, UTC).next(now));
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse("2026-02-31 09:00", now, UTC));
    }

    @Test
    void intervalsCountFromTheAnchor() {
        long now = at(2026, 12, 14, 10, 0);
        Schedule every = Schedule.parse("every 2h", now, UTC);
        assertFalse(every.once());
        assertEquals(at(2026, 12, 14, 12, 0), every.next(now));
        assertEquals(at(2026, 12, 14, 14, 0), every.next(at(2026, 12, 14, 12, 0)));
        assertEquals(at(2026, 12, 15, 10, 0), every.next(at(2026, 12, 15, 9, 59))); // after a long gap: no catching up
        assertEquals(at(2026, 12, 14, 11, 0), Schedule.parse("hourly", now, UTC).next(now));
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse("every 5m", now, UTC));
    }

    @Test
    void timesOfDay() {
        long monday10 = at(2026, 12, 14, 10, 0);
        assertEquals(at(2026, 12, 15, 7, 0), Schedule.parse("daily at 7am", monday10, UTC).next(monday10));
        assertEquals(at(2026, 12, 14, 19, 30), Schedule.parse("Every day at 19:30", monday10, UTC).next(monday10));
        assertEquals(at(2026, 12, 14, 12, 0), Schedule.parse("daily at 12pm", monday10, UTC).next(monday10));
        assertEquals(at(2026, 12, 15, 0, 15), Schedule.parse("daily at 12:15am", monday10, UTC).next(monday10));
        long friday9 = at(2026, 12, 18, 9, 0);
        assertEquals(at(2026, 12, 21, 8, 30), Schedule.parse("weekdays at 8:30", friday9, UTC).next(friday9));
        assertEquals(at(2026, 12, 19, 10, 0), Schedule.parse("weekends at 10", friday9, UTC).next(friday9));
        assertEquals(at(2026, 12, 21, 9, 0), Schedule.parse("every monday at 9am", monday10, UTC).next(monday10));
        Schedule some = Schedule.parse("mon, wed and fri at 18:00", monday10, UTC);
        assertEquals(at(2026, 12, 14, 18, 0), some.next(monday10));
        assertEquals(at(2026, 12, 16, 18, 0), some.next(at(2026, 12, 14, 18, 0)));
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse("daily at 25:00", monday10, UTC));
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse("whenever you feel like it", monday10, UTC));
    }

    @Test
    void cronLines() {
        long monday10 = at(2026, 12, 14, 10, 0);
        assertEquals(at(2026, 12, 15, 9, 0), Schedule.parse("0 9 * * 1-5", monday10, UTC).next(monday10));
        assertEquals(at(2026, 12, 21, 9, 0), Schedule.parse("0 9 * * 1-5", monday10, UTC).next(at(2026, 12, 18, 9, 0)));
        assertEquals(at(2026, 12, 14, 10, 30), Schedule.parse("*/30 * * * *", monday10, UTC).next(monday10));
        assertEquals(at(2027, 1, 1, 0, 0), Schedule.parse("0 0 1 * *", monday10, UTC).next(monday10));
        assertEquals(at(2026, 12, 20, 8, 0), Schedule.parse("0 8 * * 7", monday10, UTC).next(monday10)); // 7 is Sunday
        assertThrows(IllegalArgumentException.class, () -> Schedule.parse("61 9 * * *", monday10, UTC));
    }

    // ---- routines ----

    @Test
    void routineLifeCycle(@TempDir File dir) throws Exception {
        RoutineStore store = new RoutineStore(new File(dir, "routines.json"));
        int[] changes = {0};
        store.setOnChange(() -> changes[0]++);
        long now = System.currentTimeMillis();
        Routine r = store.create("Water the plants", "Remind me to water the plants.", "every 2h", now);
        assertEquals(now + 2 * 3_600_000L, r.nextRunAt);
        assertEquals(Routine.TOOLS_READ, r.tools);
        assertEquals(1, changes[0]);

        long first = r.nextRunAt;
        Routine started = store.started(r.id, "conv-1", first);
        assertEquals(first + 2 * 3_600_000L, started.nextRunAt);
        assertEquals(Routine.STATUS_RUNNING, started.lastStatus);
        Routine done = store.finished(r.id, Routine.STATUS_OK, "Water the plants now.");
        assertEquals(0, done.failures);
        assertEquals(Collections.singletonList("conv-1"), new RoutineStore(new File(dir, "routines.json")).get(r.id).conversations);

        for (int i = 0; i < RoutineStore.MAX_FAILURES; i++) {
            store.finished(r.id, Routine.STATUS_ERROR, "no connection");
        }
        Routine failed = store.get(r.id);
        assertFalse(failed.enabled);
        assertEquals(0, failed.nextRunAt);
        store.setEnabled(r.id, true, now);
        assertTrue(store.get(r.id).nextRunAt > now);

        store.delete(r.id);
        assertNull(store.get(r.id));
    }

    @Test
    void oneTimeRoutineStopsAfterItsRun(@TempDir File dir) throws Exception {
        RoutineStore store = new RoutineStore(new File(dir, "routines.json"));
        long now = System.currentTimeMillis();
        Routine r = store.create("Call the bank", "Remind me to call the bank.", "in 30m", now);
        assertEquals(now + 30 * 60_000L, r.nextRunAt);
        Routine started = store.started(r.id, "c", r.nextRunAt);
        assertEquals(0, started.nextRunAt);
        assertFalse(started.enabled);
        assertThrows(IllegalArgumentException.class, () -> store.setEnabled(r.id, true, now + 3_600_000L));
    }

    @Test
    void routinesToolCreatesListsAndRejects(@TempDir File dir) throws Exception {
        RoutineStore store = new RoutineStore(new File(dir, "routines.json"));
        RoutinesTool tool = new RoutinesTool(store);
        assertEquals("There are no routines.", tool.execute(args("action", "list"), CONTEXT));
        String created = tool.execute(args("action", "create", "name", "Morning briefing",
                "prompt", "Tell me the weather in Lisbon.", "schedule", "daily at 7am"), CONTEXT);
        assertTrue(created.startsWith("Created."), created);
        Routine r = store.list().get(0);
        assertTrue(created.contains(r.id), created);
        assertTrue(tool.execute(args("action", "create", "name", "x", "prompt", "y", "schedule", "soon"), CONTEXT).startsWith("Error:"));
        assertTrue(tool.execute(args("action", "create", "name", "x", "prompt", "", "schedule", "hourly"), CONTEXT).startsWith("Error:"));
        assertTrue(tool.execute(args("action", "pause", "id", "nope"), CONTEXT).startsWith("Error:"));
        // By name works too, and an update keeps what is not given.
        String updated = tool.execute(args("action", "update", "id", "morning briefing", "schedule", "weekdays at 6:30"), CONTEXT);
        assertTrue(updated.startsWith("Updated."), updated);
        assertEquals("Tell me the weather in Lisbon.", store.get(r.id).prompt);
        assertEquals("weekdays at 6:30", store.get(r.id).schedule);
        assertTrue(tool.execute(args("action", "pause", "id", r.id), CONTEXT).contains("paused"));
        assertFalse(store.get(r.id).enabled);
        assertTrue(tool.execute(args("action", "delete", "id", r.id), CONTEXT).startsWith("Deleted"));
        assertTrue(RoutinesTool.readOnly(args("action", "list")));
        assertFalse(RoutinesTool.readOnly(args("action", "create")));
    }

    // ---- skills the agent writes ----

    @Test
    void agentWritesPatchesAndDeletesASkill(@TempDir File dir) throws Exception {
        SkillManageTool tool = new SkillManageTool(dir);
        String saved = tool.execute(args("action", "create", "name", "renew-insurance",
                "description", "How to renew the car insurance on the \"Acme\" site.",
                "content", "1. Open https://acme.example\n2. Sign in with {{secret:ACME_PASSWORD}}"), CONTEXT);
        assertTrue(saved.startsWith("Saved"), saved);
        List<Skill> skills = SkillLoader.load(Collections.singletonList(dir));
        assertEquals(1, skills.size());
        assertEquals("renew-insurance", skills.get(0).name);
        assertEquals("How to renew the car insurance on the \"Acme\" site.", skills.get(0).description);
        assertTrue(skills.get(0).body().contains("acme.example"));

        assertTrue(tool.execute(args("action", "create", "name", "renew-insurance", "description", "d", "content", "c"), CONTEXT).startsWith("Error:"));
        assertTrue(tool.execute(args("action", "create", "name", "../escape", "description", "d", "content", "c"), CONTEXT).startsWith("Error:"));
        assertTrue(tool.execute(args("action", "patch", "name", "renew-insurance", "old_text", "not there", "new_text", "x"), CONTEXT).startsWith("Error:"));
        assertTrue(tool.execute(args("action", "patch", "name", "renew-insurance", "old_text", "Open https://acme.example",
                "new_text", "Open https://acme.example/renew"), CONTEXT).startsWith("Updated"));
        assertTrue(SkillLoader.load(Collections.singletonList(dir)).get(0).body().contains("/renew"));
        assertTrue(tool.execute(args("action", "delete", "name", "renew-insurance"), CONTEXT).startsWith("Deleted"));
        assertTrue(SkillLoader.load(Collections.singletonList(dir)).isEmpty());
        assertNotNull(tool.spec());
    }
}
