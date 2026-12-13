package com.termux.agent.core.routine;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** The user's routines, kept in one JSON file. */
public final class RoutineStore {

    public static final int MAX_ROUTINES = 30;
    /** A routine is paused after this many failed runs in a row. */
    public static final int MAX_FAILURES = 3;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final File file;
    private Runnable onChange;

    public RoutineStore(File file) {
        this.file = file;
    }

    /** Called after every change, so the next run can be planned again. */
    public void setOnChange(Runnable onChange) {
        this.onChange = onChange;
    }

    public synchronized List<Routine> list() {
        if (!file.isFile()) {
            return new ArrayList<>();
        }
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bytes.write(buf, 0, n);
            }
            List<Routine> list = GSON.fromJson(new String(bytes.toByteArray(), StandardCharsets.UTF_8),
                    new TypeToken<List<Routine>>() { }.getType());
            List<Routine> out = new ArrayList<>();
            if (list != null) {
                for (Routine r : list) {
                    if (r != null && r.id != null && !r.id.isEmpty()) {
                        if (r.conversations == null) {
                            r.conversations = new ArrayList<>();
                        }
                        out.add(r);
                    }
                }
            }
            return out;
        } catch (IOException | RuntimeException e) {
            return new ArrayList<>();
        }
    }

    public synchronized Routine get(String id) {
        for (Routine r : list()) {
            if (r.id.equals(id)) {
                return r;
            }
        }
        return null;
    }

    /** By id, or by name when exactly one routine has it. */
    public synchronized Routine find(String idOrName) {
        String wanted = idOrName == null ? "" : idOrName.trim();
        Routine byName = null;
        int named = 0;
        for (Routine r : list()) {
            if (r.id.equals(wanted)) {
                return r;
            }
            if (r.name.equalsIgnoreCase(wanted)) {
                byName = r;
                named++;
            }
        }
        return named == 1 ? byName : null;
    }

    /**
     * Makes a routine and plans its first run.
     *
     * @throws IllegalArgumentException when the name, the prompt or the schedule will not do
     */
    public Routine create(String name, String prompt, String schedule, long now) throws IOException {
        Routine r = new Routine();
        r.id = Long.toHexString(Double.doubleToLongBits(Math.random())).substring(4, 12);
        r.createdAt = now;
        synchronized (this) {
            List<Routine> all = list();
            if (all.size() >= MAX_ROUTINES) {
                throw new IllegalArgumentException("there are already " + MAX_ROUTINES + " routines. Delete one first.");
            }
            apply(r, name, prompt, schedule, now);
            all.add(r);
            write(all);
        }
        changed();
        return r;
    }

    /** Changes what is given (null keeps a field); a new schedule counts from {@code now}. */
    public Routine update(String id, String name, String prompt, String schedule, long now) throws IOException {
        Routine found = null;
        synchronized (this) {
            List<Routine> all = list();
            for (Routine r : all) {
                if (r.id.equals(id)) {
                    apply(r, name == null ? r.name : name, prompt == null ? r.prompt : prompt,
                            schedule == null || schedule.trim().equalsIgnoreCase(r.schedule) ? null : schedule, now);
                    found = r;
                }
            }
            if (found == null) {
                throw new IllegalArgumentException("there is no routine with id " + id + ".");
            }
            write(all);
        }
        changed();
        return found;
    }

    private static void apply(Routine r, String name, String prompt, String schedule, long now) {
        String n = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        String p = prompt == null ? "" : prompt.trim();
        if (n.isEmpty() || n.length() > 60) {
            throw new IllegalArgumentException("give the routine a short name (60 characters at most).");
        }
        if (p.isEmpty()) {
            throw new IllegalArgumentException("say what the routine should do (prompt).");
        }
        if (p.length() > 4000) {
            throw new IllegalArgumentException("the prompt is too long (4000 characters at most). Put long instructions in a skill.");
        }
        r.name = n;
        r.prompt = p;
        if (schedule != null) {
            Schedule parsed = Schedule.parse(schedule, now, TimeZone.getDefault());
            long next = parsed.next(now);
            if (next < 0) {
                throw new IllegalArgumentException("that time has already passed.");
            }
            r.schedule = schedule.trim();
            r.anchor = now;
            r.failures = 0;
            if (r.enabled) {
                r.nextRunAt = next;
            }
        }
    }

    /** Pauses or resumes; resuming plans the next run from {@code now}. */
    public void setEnabled(String id, boolean enabled, long now) throws IOException {
        mutate(id, r -> {
            r.enabled = enabled;
            r.failures = 0;
            r.nextRunAt = enabled ? Math.max(0, schedule(r).next(now)) : 0;
            if (enabled && r.nextRunAt == 0) {
                throw new IllegalArgumentException("its time has passed. Give it a new schedule.");
            }
        });
    }

    public void setTools(String id, String tools) throws IOException {
        mutate(id, r -> r.tools = Routine.TOOLS_ALL.equals(tools) ? Routine.TOOLS_ALL : Routine.TOOLS_READ);
    }

    /** Records that a run has started and plans the one after it. */
    public Routine started(String id, String conversationId, long now) throws IOException {
        return mutate(id, r -> {
            r.lastRunAt = now;
            r.lastStatus = Routine.STATUS_RUNNING;
            r.conversations.add(conversationId);
            long next = schedule(r).next(now);
            r.nextRunAt = r.enabled && next > 0 ? next : 0;
            if (next < 0) {
                r.enabled = false; // A one-time routine has had its turn.
            }
        });
    }

    /** Records how a run ended. Too many failures in a row pause the routine. */
    public Routine finished(String id, String status, String result) throws IOException {
        return mutate(id, r -> {
            r.lastStatus = status;
            String text = result == null ? "" : result.trim();
            r.lastResult = text.length() > 300 ? text.substring(0, 300) + "…" : text;
            r.failures = Routine.STATUS_ERROR.equals(status) ? r.failures + 1 : 0;
            if (r.failures >= MAX_FAILURES) {
                r.enabled = false;
                r.nextRunAt = 0;
            }
        });
    }

    /** Forgets a run's conversation (it was deleted). */
    public void forgetConversation(String id, String conversationId) throws IOException {
        mutate(id, r -> r.conversations.remove(conversationId));
    }

    public void delete(String id) throws IOException {
        synchronized (this) {
            List<Routine> all = list();
            List<Routine> kept = new ArrayList<>();
            for (Routine r : all) {
                if (!r.id.equals(id)) {
                    kept.add(r);
                }
            }
            write(kept);
        }
        changed();
    }

    private interface Change {
        void to(Routine r);
    }

    private Routine mutate(String id, Change change) throws IOException {
        Routine found = null;
        synchronized (this) {
            List<Routine> all = list();
            for (Routine r : all) {
                if (r.id.equals(id)) {
                    change.to(r);
                    found = r;
                }
            }
            if (found == null) {
                return null;
            }
            write(all);
        }
        changed();
        return found;
    }

    private void changed() {
        Runnable r = onChange;
        if (r != null) {
            r.run();
        }
    }

    public static Schedule schedule(Routine r) {
        return Schedule.parse(r.schedule, r.anchor, TimeZone.getDefault());
    }

    private void write(List<Routine> all) throws IOException {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("could not create " + dir);
        }
        File tmp = new File(dir, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(GSON.toJson(all).getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            if (!tmp.renameTo(file)) {
                throw new IOException("could not write " + file);
            }
        }
    }

    /** A time as the agent and the user read it, e.g. "Mon 2026-12-14 07:00". */
    public static String time(long millis) {
        if (millis <= 0) {
            return "not planned";
        }
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.US);
        return f.format(new java.util.Date(millis));
    }
}
