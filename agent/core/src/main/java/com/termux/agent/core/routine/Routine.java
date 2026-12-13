package com.termux.agent.core.routine;

import java.util.ArrayList;
import java.util.List;

/** A task the agent does on a schedule, without being asked each time. */
public final class Routine {

    /** May only read and look things up. */
    public static final String TOOLS_READ = "read";
    /** May use every tool, as a conversation in free mode does. Only the user can choose this. */
    public static final String TOOLS_ALL = "all";

    public static final String STATUS_OK = "ok";
    public static final String STATUS_SILENT = "silent";
    public static final String STATUS_ERROR = "error";
    public static final String STATUS_RUNNING = "running";
    /** A run that has nothing worth telling the user answers with this, and no notification is sent. */
    public static final String STATUS_SILENT_REPLY = "[SILENT]";

    public String id = "";
    public String name = "";
    /** What the agent is told each time. It starts from nothing, so this says everything. */
    public String prompt = "";
    /** See {@link Schedule}. */
    public String schedule = "";
    /** When the schedule was set: what "in 30m" and "every 2h" count from. */
    public long anchor;
    public String tools = TOOLS_READ;
    public boolean enabled = true;
    public long createdAt;
    /** 0 when nothing is planned (paused, or a one-time routine that has run). */
    public long nextRunAt;
    public long lastRunAt;
    public String lastStatus = "";
    /** The start of what the last run said. */
    public String lastResult = "";
    /** Failed runs in a row. */
    public int failures;
    /** Conversations of its latest runs, newest last. */
    public List<String> conversations = new ArrayList<>();

    public boolean allTools() {
        return TOOLS_ALL.equals(tools);
    }
}
