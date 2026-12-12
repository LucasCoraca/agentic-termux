package com.termux.app;

import android.content.Context;
import com.google.gson.Gson;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Everything one run told the chat screen, in order, so a screen that was not watching can catch
 * up: several conversations run at the same time, but only one is on screen.
 *
 * <p>The run reports to its log; the log passes each event on to the screen showing the
 * conversation, if any. A screen that opens the conversation later is first replayed the whole
 * run ({@link #attach}), from the conversation as it was when the run started
 * ({@link #baseItems()}), then gets the rest as it happens. A run that ends with nobody watching
 * is written to disk ({@link #save}), so its reply survives the app being closed before the
 * conversation is opened again.
 */
public final class AgentRunLog implements AgentService.Callback {

    private static final int RUNNING = 1, STATUS = 2, USER = 3, STEP = 4, TEXT = 5, REASONING = 6, STATS = 7,
            TOOL_START = 8, TOOL_ARGS = 9, OUTPUT = 10, ERROR_OUTPUT = 11, TOOL_RESULT = 12, SUB_AGENT = 13,
            TOOL_IMAGE = 14, COMPLETE = 15, ERROR = 16, RETRY = 17, CONTEXT = 18, COMPACT_START = 19,
            COMPACT_DONE = 20, COMPACT_FAILED = 21;
    /** The chat keeps this much of a tool's live output. */
    private static final int MAX_OUTPUT = 8000;

    private static final class Event {
        int k;
        String a, b, c, e;
        long x, y;
        double d;
        boolean f;

        Event(int k) {
            this.k = k;
        }
    }

    /** What is written to disk. */
    private static final class Saved {
        int baseItems;
        List<Event> events;
    }

    private final List<Event> mEvents = new ArrayList<>();
    private final int mBaseItems;
    private AgentService.Callback mLive;

    /** @param baseItems how many items the conversation had when the run started */
    public AgentRunLog(int baseItems) {
        mBaseItems = Math.max(0, baseItems);
    }

    /** The conversation's item count when the run started: what a replay starts from. */
    public int baseItems() {
        return mBaseItems;
    }

    /** Replays the run so far to {@code callback}, then sends it what comes next. */
    public synchronized void attach(AgentService.Callback callback) {
        if (mLive == callback) {
            return;
        }
        replay(callback);
        mLive = callback;
    }

    public synchronized void detach(AgentService.Callback callback) {
        if (mLive == callback) {
            mLive = null;
        }
    }

    /** The screen showing this run, or null. */
    public synchronized AgentService.Callback live() {
        return mLive;
    }

    /** Sends everything recorded to {@code callback}. */
    public synchronized void replay(AgentService.Callback callback) {
        for (Event e : mEvents) {
            dispatch(e, callback);
        }
    }

    private static File file(Context context, String conversationId) {
        return new File(new File(context.getFilesDir(), "agent_runs"), conversationId.replaceAll("[^A-Za-z0-9_-]", "_") + ".json");
    }

    /** Keeps the run on disk until a screen has shown it and saved the conversation. */
    public synchronized void save(Context context, String conversationId) {
        Saved saved = new Saved();
        saved.baseItems = mBaseItems;
        saved.events = mEvents;
        try {
            File file = file(context, conversationId);
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            File tmp = new File(dir, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(new Gson().toJson(saved).getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file)) {
                tmp.delete();
            }
        } catch (java.io.IOException | RuntimeException e) {
            android.util.Log.w("AgentRunLog", "could not keep the run of " + conversationId, e);
        }
    }

    /** A finished run nobody has seen yet, or null. */
    public static AgentRunLog load(Context context, String conversationId) {
        File file = file(context, conversationId);
        if (!file.isFile()) {
            return null;
        }
        try {
            Saved saved = new Gson().fromJson(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8), Saved.class);
            if (saved == null || saved.events == null) {
                return null;
            }
            AgentRunLog log = new AgentRunLog(saved.baseItems);
            for (Event e : saved.events) {
                if (e != null) {
                    log.mEvents.add(e);
                }
            }
            return log;
        } catch (java.io.IOException | RuntimeException e) {
            android.util.Log.w("AgentRunLog", "could not read the run of " + conversationId, e);
            return null;
        }
    }

    public static void delete(Context context, String conversationId) {
        File file = file(context, conversationId);
        if (file.isFile()) {
            file.delete();
        }
    }

    private synchronized void add(Event e) {
        Event last = mEvents.isEmpty() ? null : mEvents.get(mEvents.size() - 1);
        boolean merged = false;
        if (last != null && last.k == e.k) {
            if (e.k == TEXT || e.k == REASONING) {
                // One event per stretch of text instead of one per token.
                last.a = last.a + e.a;
                merged = true;
            } else if ((e.k == OUTPUT || e.k == ERROR_OUTPUT) && eq(last.a, e.a)) {
                String all = last.c + e.c;
                last.c = all.length() > MAX_OUTPUT ? all.substring(all.length() - MAX_OUTPUT) : all;
                merged = true;
            } else if (e.k == STATUS || e.k == CONTEXT || e.k == STATS) {
                // Only the latest matters.
                mEvents.set(mEvents.size() - 1, e);
                merged = true;
            }
        }
        if (!merged) {
            mEvents.add(e);
        }
        if (mLive != null) {
            dispatch(e, mLive);
        }
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static void dispatch(Event e, AgentService.Callback c) {
        switch (e.k) {
            case RUNNING:
                c.onRunningChanged(e.f);
                break;
            case STATUS:
                c.onStatus(e.a);
                break;
            case USER:
                c.onUserMessage(e.a);
                break;
            case STEP:
                c.onStep((int) e.x);
                break;
            case TEXT:
                c.onAssistantTextDelta(e.a);
                break;
            case REASONING:
                c.onReasoningDelta(e.a);
                break;
            case STATS:
                c.onGenerationStats(e.d, e.x);
                break;
            case TOOL_START:
                c.onToolCallStart(e.a, e.b);
                break;
            case TOOL_ARGS:
                c.onToolCallArgsComplete(e.a, e.b, e.c);
                break;
            case OUTPUT:
                c.onCommandOutput(e.a, e.b, e.c);
                break;
            case ERROR_OUTPUT:
                c.onCommandErrorOutput(e.a, e.b, e.c);
                break;
            case TOOL_RESULT:
                c.onToolResult(e.a, e.b, e.c);
                break;
            case SUB_AGENT:
                c.onSubAgentState(e.a, e.b, e.c, e.e);
                break;
            case TOOL_IMAGE:
                c.onToolImage(e.a, e.b, e.c);
                break;
            case COMPLETE:
                c.onComplete(e.a);
                break;
            case ERROR:
                c.onError(e.a);
                break;
            case RETRY:
                c.onRetry((int) e.x, (int) e.y, (long) e.d, e.a);
                break;
            case CONTEXT:
                c.onContextUsage(e.x, e.y, e.f);
                break;
            case COMPACT_START:
                c.onCompactionStart(e.f);
                break;
            case COMPACT_DONE:
                c.onCompactionComplete(e.x, e.y, e.a);
                break;
            case COMPACT_FAILED:
                c.onCompactionFailed(e.a);
                break;
            default:
                break;
        }
    }

    private static String s(String text) {
        return text == null ? "" : text;
    }

    @Override
    public void onRunningChanged(boolean running) {
        Event e = new Event(RUNNING);
        e.f = running;
        add(e);
    }

    @Override
    public void onStatus(String status) {
        Event e = new Event(STATUS);
        e.a = status;
        add(e);
    }

    @Override
    public void onUserMessage(String prompt) {
        Event e = new Event(USER);
        e.a = prompt;
        add(e);
    }

    @Override
    public void onStep(int step) {
        Event e = new Event(STEP);
        e.x = step;
        add(e);
    }

    @Override
    public void onAssistantTextDelta(String delta) {
        Event e = new Event(TEXT);
        e.a = s(delta);
        add(e);
    }

    @Override
    public void onReasoningDelta(String delta) {
        Event e = new Event(REASONING);
        e.a = s(delta);
        add(e);
    }

    @Override
    public void onGenerationStats(double tokensPerSecond, long outputTokens) {
        Event e = new Event(STATS);
        e.d = tokensPerSecond;
        e.x = outputTokens;
        add(e);
    }

    @Override
    public void onToolCallStart(String id, String name) {
        Event e = new Event(TOOL_START);
        e.a = id;
        e.b = name;
        add(e);
    }

    @Override
    public void onToolCallArgsComplete(String id, String toolName, String args) {
        Event e = new Event(TOOL_ARGS);
        e.a = id;
        e.b = toolName;
        e.c = args;
        add(e);
    }

    @Override
    public void onCommandOutput(String toolCallId, String toolName, String delta) {
        Event e = new Event(OUTPUT);
        e.a = toolCallId;
        e.b = toolName;
        e.c = s(delta);
        add(e);
    }

    @Override
    public void onCommandErrorOutput(String toolCallId, String toolName, String delta) {
        Event e = new Event(ERROR_OUTPUT);
        e.a = toolCallId;
        e.b = toolName;
        e.c = s(delta);
        add(e);
    }

    @Override
    public void onToolResult(String toolCallId, String toolName, String result) {
        Event e = new Event(TOOL_RESULT);
        e.a = toolCallId;
        e.b = toolName;
        e.c = result;
        add(e);
    }

    @Override
    public void onSubAgentState(String toolCallId, String agentId, String title, String state) {
        Event e = new Event(SUB_AGENT);
        e.a = toolCallId;
        e.b = agentId;
        e.c = title;
        e.e = state;
        add(e);
    }

    @Override
    public void onToolImage(String toolCallId, String toolName, String path) {
        Event e = new Event(TOOL_IMAGE);
        e.a = toolCallId;
        e.b = toolName;
        e.c = path;
        add(e);
    }

    @Override
    public void onComplete(String finalContent) {
        Event e = new Event(COMPLETE);
        e.a = finalContent;
        add(e);
    }

    @Override
    public void onError(String message) {
        Event e = new Event(ERROR);
        e.a = message;
        add(e);
    }

    @Override
    public void onRetry(int attempt, int maxAttempts, long delayMs, String reason) {
        Event e = new Event(RETRY);
        e.x = attempt;
        e.y = maxAttempts;
        e.d = delayMs;
        e.a = reason;
        add(e);
    }

    @Override
    public void onContextUsage(long usedTokens, long contextWindow, boolean exact) {
        Event e = new Event(CONTEXT);
        e.x = usedTokens;
        e.y = contextWindow;
        e.f = exact;
        add(e);
    }

    @Override
    public void onCompactionStart(boolean automatic) {
        Event e = new Event(COMPACT_START);
        e.f = automatic;
        add(e);
    }

    @Override
    public void onCompactionComplete(long tokensBefore, long tokensAfter, String summary) {
        Event e = new Event(COMPACT_DONE);
        e.x = tokensBefore;
        e.y = tokensAfter;
        e.a = summary;
        add(e);
    }

    @Override
    public void onCompactionFailed(String message) {
        Event e = new Event(COMPACT_FAILED);
        e.a = message;
        add(e);
    }
}
