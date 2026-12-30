package com.agentic.desktop;

import com.agentic.desktop.Conversation.Item;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.routine.Routine;
import com.termux.agent.core.routine.RoutineStore;
import com.termux.agent.core.routine.RoutinesTool;
import com.termux.agent.core.routine.Schedule;
import com.termux.agent.core.tool.ToolRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

/**
 * What the agent does on a schedule. While this process runs it looks at the clock itself; a
 * systemd timer set for the earliest routine starts it when it does not.
 */
final class Routines implements Feature {

    private static final String UNIT = "agentic-routines";
    /** A run that was due while the computer was off still happens if it is noticed this soon after. */
    private static final long CATCH_UP_MILLIS = 12 * 3_600_000L;
    /** What a routine may use unless the user allowed it every tool: looking, not changing. */
    private static final Set<String> READ_TOOLS = Set.of("read", "list", "skill", "conversations", "browser", "agent",
            "subagents", "notifications");
    /** A routine keeps the conversations of this many of its latest runs. */
    private static final int KEPT_RUNS = 3;

    private final Host host;
    private final RoutineStore store;
    private final Wake wake;
    private final Gson gson = new Gson();
    /** Without systemd this process has to stay to be on time. */
    private volatile boolean stay;

    Routines(Host host) {
        this.host = host;
        this.store = new RoutineStore(host.dirs().agent().resolve("routines.json").toFile());
        this.wake = new Wake(host.dirs());
        store.setOnChange(() -> {
            host.threads().execute(this::plan);
            host.broadcast("routines", new JsonObject());
        });
        host.method("routines.list", p -> list());
        host.method("routines.check", p -> {
            long now = System.currentTimeMillis();
            long next = Schedule.parse(p.get("schedule").getAsString(), now, TimeZone.getDefault()).next(now);
            JsonObject o = new JsonObject();
            o.addProperty("next", Math.max(0, next));
            return o;
        });
        host.method("routines.save", this::save);
        host.method("routines.delete", p -> {
            store.delete(p.get("id").getAsString());
            return JsonNull.INSTANCE;
        });
        host.method("routines.run", p -> {
            start(p.get("id").getAsString());
            return JsonNull.INSTANCE;
        });
        host.threads().execute(() -> {
            for (Routine r : store.list()) {
                if (Routine.STATUS_RUNNING.equals(r.lastStatus)) {
                    quietly(() -> store.finished(r.id, Routine.STATUS_ERROR, "It was interrupted."));
                }
            }
            plan();
        });
        // By the clock, not by waiting until then: that would not count the time the computer slept.
        host.timer().scheduleWithFixedDelay(this::runDue, 2, 5, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------ settings page

    private JsonArray list() {
        JsonArray out = new JsonArray();
        for (Routine r : store.list()) {
            JsonObject o = gson.toJsonTree(r).getAsJsonObject();
            boolean once = false;
            try {
                once = RoutineStore.schedule(r).once();
            } catch (IllegalArgumentException e) {
                // Written by hand; shown as it is.
            }
            o.addProperty("once", once);
            o.addProperty("pausedByFailures", r.failures >= RoutineStore.MAX_FAILURES);
            out.add(o);
        }
        return out;
    }

    private com.google.gson.JsonElement save(JsonObject p) throws IOException {
        long now = System.currentTimeMillis();
        try {
            String name = Args.string(p, "name");
            String prompt = Args.string(p, "prompt");
            String schedule = Args.string(p, "schedule");
            boolean enabled = !p.has("enabled") || p.get("enabled").getAsBoolean();
            Routine saved = Args.string(p, "id").isEmpty() ? store.create(name, prompt, schedule, now)
                    : store.update(p.get("id").getAsString(), name, prompt, schedule, now);
            store.setTools(saved.id, p.has("allTools") && p.get("allTools").getAsBoolean() ? Routine.TOOLS_ALL : Routine.TOOLS_READ);
            if (enabled != saved.enabled) {
                store.setEnabled(saved.id, enabled, now);
            }
            return gson.toJsonTree(saved.id);
        } catch (IllegalArgumentException e) {
            String text = e.getMessage();
            throw new IllegalArgumentException(Character.toUpperCase(text.charAt(0)) + text.substring(1));
        }
    }

    // ------------------------------------------------------------------ the clock

    /** Sets the timer for the earliest routine due, or removes it when none is planned. */
    private synchronized void plan() {
        long earliest = 0;
        for (Routine r : store.list()) {
            if (r.enabled && r.nextRunAt > 0 && (earliest == 0 || r.nextRunAt < earliest)) {
                earliest = r.nextRunAt;
            }
        }
        try {
            if (earliest == 0) {
                stay = false;
                wake.cancel(UNIT);
                Files.deleteIfExists(autostart());
                return;
            }
            String launcher = System.getenv("AGENTIC_DAEMON");
            if (launcher == null) {
                throw new IOException("not started by its launcher");
            }
            // A second one ends at once if this process is still here.
            wake.plan(UNIT, "Starts the agent for its next routine", Wake.at(earliest), true, List.of(launcher));
            stay = false;
        } catch (IOException e) {
            System.err.println("routines run only while the agent is open: " + e.getMessage());
            stay = earliest > 0;
            if (stay) {
                startAtLogin();
            }
        }
    }

    private Path autostart() {
        return host.dirs().config.resolveSibling("autostart").resolve("com.agentic.Desktop.routines.desktop");
    }

    private void startAtLogin() {
        String launcher = System.getenv("AGENTIC_DAEMON");
        if (launcher == null || Files.exists(autostart())) {
            return;
        }
        quietly(() -> {
            Files.createDirectories(autostart().getParent());
            Dirs.write(autostart(), "[Desktop Entry]\nType=Application\nName=Agent routines\nNoDisplay=true\nExec=\""
                    + launcher.replace("\\", "\\\\").replace("\"", "\\\"").replace("%", "%%") + "\"\n");
        });
    }

    @Override
    public boolean busy() {
        return stay || store.list().stream().anyMatch(r -> r.enabled && r.nextRunAt > 0
                && r.nextRunAt - System.currentTimeMillis() < 90_000);
    }

    /** Starts every routine whose time has come. */
    private void runDue() {
        long now = System.currentTimeMillis();
        for (Routine r : store.list()) {
            if (!r.enabled || r.nextRunAt <= 0 || r.nextRunAt > now) {
                continue;
            }
            if (now - r.nextRunAt > CATCH_UP_MILLIS && !once(r)) {
                // Long overdue (the computer was off for a day): skip to the next time instead.
                quietly(() -> store.setEnabled(r.id, true, now));
                continue;
            }
            start(r.id);
        }
    }

    private static boolean once(Routine r) {
        try {
            return RoutineStore.schedule(r).once();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ runs

    private void start(String id) {
        if (host.agent().runs().stream().anyMatch(run -> run.routine != null && run.routine.id.equals(id))) {
            return; // Its last run is still going.
        }
        try {
            Path folder = host.dirs().home.resolve("Agent");
            Files.createDirectories(folder);
            Conversation c = host.store().create(folder.toString(), Conversation.ASK);
            Routine routine = store.started(id, c.id, System.currentTimeMillis());
            if (routine == null) {
                host.store().delete(c.id);
                return;
            }
            c.title = routine.name;
            // Older runs make room.
            while (routine.conversations.size() > KEPT_RUNS) {
                String old = routine.conversations.remove(0);
                store.forgetConversation(id, old);
                quietly(() -> host.deleteConversation(old));
            }
            host.agent().startRoutine(c, routine);
        } catch (IOException | RuntimeException e) {
            System.err.println("routine not started: " + id + ": " + e);
        }
    }

    @Override
    public void tools(ToolRegistry registry, Run run) {
        if (run.routine == null) { // A scheduled run changes nothing that outlasts it.
            registry.add(new RoutinesTool(store));
        }
    }

    @Override
    public String prompt(Run run) {
        if (run.routine == null) {
            return "";
        }
        return "## Scheduled run\nThis is your routine \"" + run.routine.name
                + "\", started by its schedule. The user is not watching and cannot answer questions,"
                + " so do not ask any: do the task below and end with the message for the user,"
                + " which they get as a notification. Put what matters in its first sentence. If"
                + " there is nothing worth telling them, answer exactly " + Routine.STATUS_SILENT_REPLY + " and nothing else. "
                + (run.routine.allTools() ? "Saved passwords are not available in a scheduled run."
                : "You can read files, load skills, look at earlier conversations, read the calendar"
                + " and the computer's notifications, and use the browser."
                + " Tools that change things (shell, write and others) and saved passwords are refused"
                + " here: do not retry them, finish with what you have and say what you could not do.");
    }

    /** Said again next to the task, where models heed it; the chat shows the task alone. */
    static String withNote(String prompt) {
        return prompt + "\n\n(This is a scheduled run and nobody is reading along. Your last message is"
                + " sent to the user as a notification. If the task leaves nothing worth telling them,"
                + " that last message must be exactly " + Routine.STATUS_SILENT_REPLY + " and nothing else.)";
    }

    @Override
    public PermissionDecision decide(Run run, ToolCall call, JsonObject args) {
        if (run.routine != null) {
            // Nobody is there to ask: the routine's own limits decide.
            if (!Secrets.used(call).isEmpty()) {
                return PermissionDecision.deny("saved passwords cannot be used in a scheduled run");
            }
            if (run.routine.allTools() || READ_TOOLS.contains(call.name()) || CalendarTool.readOnly(call.name(), args)
                    || host.agent().harmless(call.name())) {
                return PermissionDecision.allow();
            }
            return PermissionDecision.deny("this is a scheduled run and the user is not here to allow " + call.name()
                    + ". This routine may only read and look things up. Do not retry: finish with what you have"
                    + " and tell the user what you could not do");
        }
        if (RoutinesTool.NAME.equals(call.name())) {
            if (RoutinesTool.readOnly(args)) {
                return PermissionDecision.allow();
            }
            // Setting up something that runs later, unwatched, is always shown to the user first.
            JsonObject q = new JsonObject();
            q.addProperty("action", Args.string(args, "action"));
            for (String key : List.of("name", "prompt", "schedule")) {
                q.addProperty(key, Args.string(args, key));
            }
            Routine known = store.find(Args.string(args, "id"));
            if (known != null) {
                q.addProperty("known", known.name);
            }
            return run.askFor("routine", q).isPresent() ? PermissionDecision.allow() : PermissionDecision.deny("denied by user");
        }
        return null;
    }

    @Override
    public void ended(Run run) {
        if (run.routine == null) {
            return;
        }
        run.quiet = true; // It has a notification of its own.
        Conversation c = run.conversation;
        String reply = "";
        synchronized (c) {
            for (Item item : c.items) {
                if ((Item.ASSISTANT.equals(item.type) || Item.ERROR.equals(item.type)) && item.content != null && !item.content.isBlank()) {
                    reply = item.content;
                }
            }
        }
        boolean error = run.failed;
        boolean silent = !error && reply.contains(Routine.STATUS_SILENT_REPLY);
        Routine after = null;
        try {
            after = store.finished(run.routine.id, error ? Routine.STATUS_ERROR : silent ? Routine.STATUS_SILENT
                    : Routine.STATUS_OK, Notifier.plain(reply));
        } catch (IOException | RuntimeException e) {
            System.err.println("routine result not recorded: " + e);
        }
        boolean watched = host.isWatched(c);
        if (silent && !watched) {
            // Nothing to tell: no notification, and no conversation left behind once windows know it ended.
            host.timer().schedule(() -> quietly(() -> {
                store.forgetConversation(run.routine.id, c.id);
                host.deleteConversation(c.id);
            }), 300, TimeUnit.MILLISECONDS);
        } else if (!watched && !run.isStopped()) {
            boolean paused = after != null && !after.enabled && after.failures >= RoutineStore.MAX_FAILURES;
            host.notifier().show(c.id, run.routine.name + (!error ? "" : paused ? " failed three times and is paused" : " failed"),
                    reply.isEmpty() ? "Done" : reply);
        }
    }

    @Override
    public void removed(String conversationId) {
        for (Routine r : store.list()) {
            if (r.conversations.contains(conversationId)) {
                quietly(() -> store.forgetConversation(r.id, conversationId));
            }
        }
    }

    private interface Task {
        void run() throws IOException;
    }

    private static void quietly(Task task) {
        try {
            task.run();
        } catch (IOException | RuntimeException e) {
            System.err.println("routines: " + e);
        }
    }
}
