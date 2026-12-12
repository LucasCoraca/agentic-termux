package com.termux.agent.core;

import com.termux.agent.core.tool.AgentTool;
import com.termux.agent.core.tool.CommandOutputListener;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * The sub-agents of one main agent: starts them (waiting for the report, or in the background),
 * keeps what each one is doing so it can be watched, passes messages to them while they work, and
 * hands the main agent the reports of the ones that worked in the background.
 *
 * <p>A sub-agent that waits blocks the main agent's tool call until its report is ready, so only
 * the user can talk to it meanwhile. One started in the background returns at once: the main agent
 * goes on, can look at it ({@link #status}), send it instructions ({@link #send}), wait for it
 * ({@link #await}) or stop it ({@link #stop}), and gets its report as a message when it finishes
 * ({@link #takeNotices}).
 */
public final class SubAgents {

    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String STOPPED = "stopped";
    public static final String FAILED = "error";

    private static final int MAX_REPORT = 30_000;
    private static final int MAX_ACTIVITY = 60;
    private static final int STATUS_STEPS = 15;

    /** What the app shows of a sub-agent. */
    public static final class Info {
        public final String id;
        public final String title;
        /** The id of the agent tool call that started it. */
        public final String callId;
        public final String state;
        public final boolean background;

        Info(String id, String title, String callId, String state, boolean background) {
            this.id = id;
            this.title = title;
            this.callId = callId;
            this.state = state;
            this.background = background;
        }
    }

    private final class Handle {
        final String id;
        final String title;
        final String callId;
        final AgentEngine engine;
        final CommandOutputListener out;
        final Deque<String> activity = new ArrayDeque<>();
        final StringBuilder text = new StringBuilder();
        boolean background;
        String state = RUNNING;
        String report = "";
        String failure;
        String lastText = "";
        String stoppedBy = "the user";
        int toolCalls;
        long startedAt = System.currentTimeMillis();
        long endedAt;
        /** The tool it keeps repeating, once its loop detector warned it; null otherwise. */
        String loopTool;
        boolean loopStopped;
        boolean loopNoticed;
        /** Its result already reached the main agent (as a tool result or a message). */
        boolean delivered;

        Handle(AgentEngine engine, String title, String callId, CommandOutputListener out, boolean background) {
            this.engine = engine;
            this.id = engine.agentId();
            this.title = title;
            this.callId = callId;
            this.out = out;
            this.background = background;
        }

        void emit(String line) {
            synchronized (lock) {
                activity.add(line);
                while (activity.size() > MAX_ACTIVITY) {
                    activity.removeFirst();
                }
            }
            if (out != null) {
                out.onOutput(line + "\n");
            }
        }

        final AgentListener listener = new AgentListener() {
            @Override
            public void onStep(int step) {
                synchronized (lock) {
                    if (text.length() > 0) {
                        lastText = text.toString();
                        text.setLength(0);
                    }
                }
            }

            @Override
            public void onAssistantTextDelta(String delta) {
                synchronized (lock) {
                    text.append(delta);
                    if (text.length() > 4000) {
                        text.delete(0, text.length() - 2000);
                    }
                }
            }

            @Override
            public void onToolCallArgsComplete(String callId, String toolName, String toolArgs) {
                synchronized (lock) {
                    toolCalls++;
                }
                emit("• " + toolName + AgentTool.brief(toolArgs));
            }

            @Override
            public void onToolResult(String toolCallId, String toolName, String result) {
                if (result != null && (result.startsWith("Error") || result.startsWith("Permission denied"))) {
                    emit("  ✗ " + firstLine(result, 120));
                }
            }

            @Override
            public void onRetry(int attempt, int maxAttempts, long delayMs, Throwable error) {
                emit("  retrying (" + attempt + "/" + maxAttempts + ")…");
            }

            @Override
            public void onSteerMessage(String from, String message) {
                emit("→ message from " + from + ": " + firstLine(message.replace('\n', ' '), 200));
            }

            @Override
            public void onLoopDetected(String stage, String toolName) {
                boolean tell = false;
                synchronized (lock) {
                    loopTool = toolName;
                    if ("stopped".equals(stage)) {
                        loopStopped = true;
                    } else if (background && !loopNoticed) {
                        loopNoticed = true;
                        tell = true;
                    }
                }
                if ("warning".equals(stage)) {
                    emit("  ⚠ loop detected: repeating " + toolName + " with the same result");
                } else if ("blocked".equals(stage)) {
                    emit("  ⚠ still looping: " + toolName + " was not run again");
                } else {
                    emit("  ⚠ stopped: it kept repeating " + toolName);
                }
                if (tell) {
                    // The main agent is not waiting on this one: let it step in.
                    addNotice(Handle.this, false, "[Sub-agent " + id + " \"" + title + "\" seems stuck in a loop: it keeps "
                            + "calling `" + toolName + "` with the same arguments and gets the same result. It was told. "
                            + "If it does not recover, send it new instructions (subagents, action send) or stop it "
                            + "(action stop).]");
                }
            }
        };
    }

    private static final class Notice {
        final Handle handle;
        final boolean finish;
        final String text;

        Notice(Handle handle, boolean finish, String text) {
            this.handle = handle;
            this.finish = finish;
            this.text = text;
        }
    }

    private final AgentEngine parent;
    private final Object lock = new Object();
    private final Map<String, Handle> handles = new LinkedHashMap<>();
    private final List<Notice> notices = new ArrayList<>();

    SubAgents(AgentEngine parent) {
        this.parent = parent;
    }

    /** Starts a sub-agent on this thread and returns its result once it has finished. */
    public String run(String title, String prompt, String callId, CommandOutputListener out) {
        Handle h = create(title, callId, out, false);
        h.emit("Sub-agent " + h.id + " started");
        execute(h, prompt);
        synchronized (lock) {
            h.delivered = true;
            return resultText(h);
        }
    }

    /** Starts a sub-agent on its own thread and returns at once. */
    public String startInBackground(String title, String prompt, String callId, CommandOutputListener out) {
        Handle h = create(title, callId, out, true);
        h.emit("Sub-agent " + h.id + " started in the background");
        launch(h, prompt);
        return "Started sub-agent " + h.id + " (\"" + h.title + "\") in the background. It keeps working while you go on, "
                + "and its report will reach you as a message when it finishes. Meanwhile, with the subagents tool: "
                + "status shows what it is doing, send gives it new instructions, wait pauses until it finishes, "
                + "stop ends it.";
    }

    /** One line per sub-agent. */
    public String list() {
        synchronized (lock) {
            if (handles.isEmpty()) {
                return "No sub-agents were started.";
            }
            StringBuilder sb = new StringBuilder();
            for (Handle h : handles.values()) {
                sb.append(line(h)).append('\n');
            }
            return sb.toString().trim();
        }
    }

    /** What a sub-agent is doing: its state, last steps and latest text; its result once finished. */
    public String status(String id) {
        if (id == null || id.isEmpty()) {
            return list();
        }
        synchronized (lock) {
            Handle h = handles.get(id);
            if (h == null) {
                return unknown(id);
            }
            if (!RUNNING.equals(h.state)) {
                String result = resultText(h);
                deliver(h);
                return line(h) + "\n\n" + result;
            }
            StringBuilder sb = new StringBuilder(line(h));
            if (h.loopTool != null) {
                sb.append("\nWarning: its loop detector fired; it has been repeating `").append(h.loopTool)
                        .append("` with the same result.");
            }
            sb.append("\nRecent steps:\n").append(steps(h, STATUS_STEPS));
            String said = h.text.length() > 0 ? h.text.toString() : h.lastText;
            if (!said.trim().isEmpty()) {
                sb.append("\nIts latest text: ").append(tail(said.trim(), 800));
            }
            return sb.toString();
        }
    }

    /**
     * Gives a sub-agent a message from the main agent. A running one reads it before its next
     * step; a finished one is started again with it, keeping its earlier context.
     */
    public String send(String id, String message) {
        if (message == null || message.trim().isEmpty()) {
            return "Error: message is required.";
        }
        Handle h;
        synchronized (lock) {
            h = handles.get(id);
            if (h == null) {
                return unknown(id);
            }
            if (RUNNING.equals(h.state)) {
                h.engine.steer("main agent", message);
                return "Message queued for " + h.id + ": it reads it before its next step.";
            }
            h.state = RUNNING;
            h.background = true;
            h.delivered = false;
            h.loopTool = null;
            h.loopStopped = false;
            h.loopNoticed = false;
            h.failure = null;
            h.startedAt = System.currentTimeMillis();
            removeFinishNotices(h);
        }
        h.engine.subAgentStarted(h.title);
        notifyState(h);
        h.emit("Sub-agent " + h.id + " continued with a message from the main agent");
        launch(h, AgentEngine.steerText("main agent", message.trim()));
        return h.id + " had already finished, so it was started again with your message (it keeps its earlier "
                + "context). It works in the background; its new report will reach you when it finishes.";
    }

    /** Gives a running sub-agent a message from the user; false if it is not running. */
    public boolean steerFromUser(String id, String message) {
        synchronized (lock) {
            Handle h = handles.get(id);
            if (h == null || !RUNNING.equals(h.state) || message == null || message.trim().isEmpty()) {
                return false;
            }
            h.engine.steer("user", message);
            return true;
        }
    }

    /** Stops a running sub-agent on the user's request; false if it is not running. */
    public boolean stopFromUser(String id) {
        synchronized (lock) {
            Handle h = handles.get(id);
            if (h == null || !RUNNING.equals(h.state)) {
                return false;
            }
            h.stoppedBy = "the user";
            h.engine.cancel();
            return true;
        }
    }

    /** Stops a sub-agent for the main agent and returns what it had done. */
    public String stop(String id) {
        Handle h;
        synchronized (lock) {
            h = handles.get(id);
            if (h == null) {
                return unknown(id);
            }
            if (!RUNNING.equals(h.state)) {
                return h.id + " is not running (" + h.state + ").";
            }
            h.stoppedBy = "you";
            h.engine.cancel();
            long end = System.currentTimeMillis() + 5000;
            while (RUNNING.equals(h.state) && System.currentTimeMillis() < end) {
                try {
                    lock.wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (RUNNING.equals(h.state)) {
                return "Asked " + h.id + " to stop; it is finishing its current step.";
            }
            String result = resultText(h);
            deliver(h);
            return result;
        }
    }

    /**
     * Waits until one of the sub-agents working in the background finishes ({@code ids} empty: any
     * of them), at most {@code timeoutSeconds}, and returns the results that are ready.
     */
    public String await(List<String> ids, int timeoutSeconds, BooleanSupplier abort) {
        long end = System.currentTimeMillis() + Math.max(1, Math.min(timeoutSeconds, 600)) * 1000L;
        synchronized (lock) {
            List<Handle> selected = new ArrayList<>();
            if (ids == null || ids.isEmpty()) {
                selected.addAll(handles.values());
            } else {
                for (String id : ids) {
                    Handle h = handles.get(id);
                    if (h == null) {
                        return unknown(id);
                    }
                    selected.add(h);
                }
            }
            while (true) {
                StringBuilder ready = new StringBuilder();
                List<Handle> running = new ArrayList<>();
                for (Handle h : selected) {
                    if (RUNNING.equals(h.state)) {
                        running.add(h);
                    } else if (!h.delivered) {
                        ready.append(line(h)).append('\n').append(resultText(h)).append("\n\n");
                        deliver(h);
                    }
                }
                if (ready.length() > 0) {
                    if (!running.isEmpty()) {
                        ready.append("Still running:\n");
                        for (Handle h : running) {
                            ready.append(line(h)).append('\n');
                        }
                    }
                    return ready.toString().trim();
                }
                if (running.isEmpty()) {
                    return "No sub-agent is running, and every report was already given to you.\n" + list();
                }
                if (abort != null && abort.getAsBoolean()) {
                    return "Stopped waiting: the run was stopped.";
                }
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    StringBuilder sb = new StringBuilder("None finished yet. Still running:\n");
                    for (Handle h : running) {
                        sb.append(line(h)).append('\n');
                        if (!h.activity.isEmpty()) {
                            sb.append("  last step: ").append(h.activity.getLast().trim()).append('\n');
                        }
                    }
                    return sb.toString().trim();
                }
                try {
                    lock.wait(Math.min(left, 200));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "Stopped waiting: interrupted.";
                }
            }
        }
    }

    /** Sub-agents and their states, oldest first, for the app. */
    public List<Info> snapshot() {
        synchronized (lock) {
            List<Info> infos = new ArrayList<>();
            for (Handle h : handles.values()) {
                infos.add(new Info(h.id, h.title, h.callId, h.state, h.background));
            }
            return infos;
        }
    }

    /** Messages for the main agent that came up since the last call: reports and loop warnings. */
    List<String> takeNotices() {
        synchronized (lock) {
            List<String> texts = new ArrayList<>();
            for (Notice n : notices) {
                texts.add(n.text);
                if (n.finish) {
                    n.handle.delivered = true;
                }
            }
            notices.clear();
            return texts;
        }
    }

    boolean hasNotices() {
        synchronized (lock) {
            return !notices.isEmpty();
        }
    }

    /** Whether a sub-agent whose report the main agent has not asked to wait for is still working. */
    boolean hasRunningBackground() {
        synchronized (lock) {
            for (Handle h : handles.values()) {
                if (h.background && RUNNING.equals(h.state)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Waits up to {@code ms} for a notice. */
    void awaitNotice(long ms) {
        synchronized (lock) {
            if (notices.isEmpty()) {
                try {
                    lock.wait(ms);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** Stops every sub-agent still working (the main agent was stopped or ended its run). */
    void stopAll() {
        synchronized (lock) {
            for (Handle h : handles.values()) {
                if (RUNNING.equals(h.state)) {
                    h.engine.cancel();
                }
            }
        }
    }

    private Handle create(String title, String callId, CommandOutputListener out, boolean background) {
        String name = title == null || title.trim().isEmpty() ? "Sub-agent" : title.trim();
        AgentEngine child = parent.newSubAgent(name);
        Handle h = new Handle(child, name, callId, out, background);
        synchronized (lock) {
            handles.put(h.id, h);
        }
        notifyState(h);
        return h;
    }

    private void launch(final Handle h, final String prompt) {
        Thread t = new Thread(() -> execute(h, prompt), "sub-agent-" + h.id);
        t.setDaemon(true);
        t.start();
    }

    /** Runs the sub-agent to its end on this thread and records how it ended. */
    private void execute(Handle h, String prompt) {
        String report = "";
        String failure = null;
        AgentTool.enter(h.title);
        try {
            report = h.engine.run(prompt, h.listener);
        } catch (RuntimeException e) {
            failure = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            AgentTool.leave();
            h.engine.finishSubAgent();
        }
        synchronized (lock) {
            h.report = report == null ? "" : report;
            h.failure = failure;
            h.endedAt = System.currentTimeMillis();
            if (failure != null) {
                h.state = FAILED;
            } else if (h.loopStopped) {
                h.state = FAILED;
            } else if (h.engine.isCancelled()) {
                h.state = STOPPED;
            } else {
                h.state = DONE;
            }
            if (h.background) {
                notices.add(new Notice(h, true, "[Sub-agent " + h.id + " \"" + h.title + "\" finished]\n" + resultText(h)));
            }
            lock.notifyAll();
        }
        if (DONE.equals(h.state)) {
            h.emit("Sub-agent finished: " + calls(h.toolCalls));
        } else if (STOPPED.equals(h.state)) {
            h.emit("Sub-agent stopped");
        }
        notifyState(h);
    }

    private void addNotice(Handle h, boolean finish, String text) {
        synchronized (lock) {
            notices.add(new Notice(h, finish, text));
            lock.notifyAll();
        }
    }

    private void notifyState(Handle h) {
        AgentEngine.SubAgentHooks hooks = parent.subAgentHooks();
        if (hooks != null) {
            String state;
            synchronized (lock) {
                state = h.state;
            }
            hooks.onSubAgentState(h.id, h.title, h.callId, state);
        }
    }

    /** The main agent has this one's result: don't also send it as a message. Holds the lock. */
    private void deliver(Handle h) {
        h.delivered = true;
        removeFinishNotices(h);
    }

    private void removeFinishNotices(Handle h) {
        for (Iterator<Notice> it = notices.iterator(); it.hasNext(); ) {
            Notice n = it.next();
            if (n.handle == h && n.finish) {
                it.remove();
            }
        }
    }

    /** What the main agent is told when the sub-agent ends. Holds the lock. */
    private String resultText(Handle h) {
        if (h.failure != null) {
            return "Error: the sub-agent failed: " + h.failure + lastSteps(h);
        }
        if (h.loopStopped) {
            return "The sub-agent was stopped because it was stuck in a loop: it kept calling `" + h.loopTool
                    + "` with the same arguments and the same result after being told to change approach. It wrote "
                    + "no report." + lastSteps(h)
                    + "\nDo not give it the same task the same way: do this part yourself, or start one with "
                    + "different, more specific instructions.";
        }
        if (STOPPED.equals(h.state)) {
            return "The sub-agent was stopped by " + h.stoppedBy + " before it finished." + lastSteps(h);
        }
        String report = h.report;
        if (report.trim().isEmpty()) {
            return "The sub-agent finished without a report.";
        }
        if (report.length() > MAX_REPORT) {
            report = report.substring(0, MAX_REPORT) + "\n[report cut at " + MAX_REPORT + " characters]";
        }
        return "Report from the sub-agent (" + calls(h.toolCalls) + "):\n\n" + report;
    }

    private String lastSteps(Handle h) {
        String steps = steps(h, 8);
        return steps.isEmpty() ? "" : "\nIts last steps:\n" + steps;
    }

    private String steps(Handle h, int max) {
        StringBuilder sb = new StringBuilder();
        int skip = Math.max(0, h.activity.size() - max);
        for (String line : h.activity) {
            if (skip-- > 0) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private String line(Handle h) {
        long seconds = ((RUNNING.equals(h.state) ? System.currentTimeMillis() : h.endedAt) - h.startedAt) / 1000;
        String state;
        if (RUNNING.equals(h.state)) {
            state = "running for " + seconds + "s";
        } else if (h.loopStopped) {
            state = "stopped for looping after " + seconds + "s";
        } else if (FAILED.equals(h.state)) {
            state = "failed after " + seconds + "s";
        } else if (STOPPED.equals(h.state)) {
            state = "stopped after " + seconds + "s";
        } else {
            state = "finished in " + seconds + "s";
        }
        return h.id + " \"" + h.title + "\": " + state + ", " + calls(h.toolCalls) + (h.background ? " (background)" : "");
    }

    private String unknown(String id) {
        return "Error: there is no sub-agent \"" + id + "\". " + list();
    }

    private static String calls(int n) {
        return n + (n == 1 ? " tool call" : " tool calls");
    }

    private static String tail(String s, int max) {
        return s.length() > max ? "…" + s.substring(s.length() - max) : s;
    }

    private static String firstLine(String s, int max) {
        int nl = s.indexOf('\n');
        String line = nl >= 0 ? s.substring(0, nl) : s;
        return line.length() > max ? line.substring(0, max - 1) + "…" : line;
    }
}
