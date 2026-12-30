package com.agentic.desktop;

import com.agentic.desktop.Conversation.Item;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.AgentEngine;
import com.termux.agent.core.AgentListener;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.tool.AgentTool;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import okhttp3.Call;
import okhttp3.OkHttpClient;

/**
 * One run of the agent in a conversation. Turns what the engine reports into changes of the
 * conversation's items, and tells the windows about each change. Items only change with the
 * conversation's monitor held, so a window that opens it midway misses nothing.
 */
final class Run implements AgentListener {

    /** Live output kept per tool call; the full result still reaches the model. */
    private static final int MAX_OUTPUT = 40_000;
    private static final int MAX_RESULT = 20_000;
    private static final String CANCELLED = "Stopped by user";
    private static final AtomicInteger REQUEST_IDS = new AtomicInteger();

    /** Sends an event to every window. */
    interface Events {
        void send(String event, Conversation c, JsonObject data);

        void changed(Conversation c);

        void waiting(Conversation c, String question);
    }

    final Conversation conversation;
    final OkHttpClient http;
    /** This run's requests, so Stop can break off one whose server is silent. */
    private final Set<Call> calls = ConcurrentHashMap.newKeySet();
    private final Events events;
    private final Gson gson = new Gson();
    /** Messages sent while it works that the engine has not read yet. */
    private final Queue<String> unread = new ConcurrentLinkedQueue<>();
    private AgentEngine engine;
    private volatile boolean stopped;
    private Runnable onStop;
    volatile boolean failed;
    /** The routine this is a scheduled run of, or null. */
    com.termux.agent.core.routine.Routine routine;
    /** Its end needs no notification. */
    volatile boolean quiet;
    /** Only compacts the conversation; there is no answer to show. */
    boolean compactOnly;

    /** What the user typed, shown instead of what it was expanded to. */
    private final String shownPrompt;
    private final List<String> attachments;

    private int assistant = -1;
    private long thinkingSince;
    /** Where the current request's items start: dropped if it is sent again. */
    private int stepStart;
    private int compaction = -1;
    private String status = "Working";

    /** One question at a time: sub-agents working together wait their turn. */
    private final ReentrantLock asking = new ReentrantLock(true);
    private JsonObject question;
    private CompletableFuture<Boolean> answer;
    /** What the user entered with the answer, for questions that ask for something. */
    private JsonElement entered;

    Run(Conversation conversation, String prompt, List<String> attachments, OkHttpClient http, Events events) {
        this.conversation = conversation;
        this.shownPrompt = prompt;
        this.attachments = attachments;
        this.http = http.newBuilder().addInterceptor(chain -> {
            calls.add(chain.call());
            if (stopped) {
                chain.call().cancel();
            }
            return chain.proceed(chain.request());
        }).build();
        this.events = events;
    }

    // ------------------------------------------------------------------ control

    /** The engine is ready: hands over what arrived before it. */
    synchronized void started(AgentEngine engine) {
        this.engine = engine;
        for (String text : unread) {
            engine.steer("user", text);
        }
    }

    List<String> attachments() {
        return attachments == null ? List.of() : attachments;
    }

    boolean isStopped() {
        return stopped;
    }

    synchronized void steer(String text) {
        unread.add(text);
        if (engine != null) {
            engine.steer("user", text);
        }
    }

    /** What was sent too late for the engine to read. */
    String unread() {
        return String.join("\n\n", unread);
    }

    synchronized boolean steerSubAgent(String agentId, String text) {
        return engine != null && engine.subAgents().steerFromUser(agentId, text);
    }

    synchronized boolean stopSubAgent(String agentId) {
        return engine != null && engine.subAgents().stopFromUser(agentId);
    }

    /** Something else to end on Stop than the engine: at once, if it was pressed already. */
    synchronized void onStop(Runnable end) {
        onStop = end;
        if (stopped) {
            end.run();
        }
    }

    /** The newest call of this tool that is going on, or an empty string. */
    String going(String tool) {
        synchronized (conversation) {
            for (int i = conversation.items.size() - 1; i >= 0; i--) {
                Item item = conversation.items.get(i);
                if (Item.TOOL.equals(item.type) && tool.equals(item.name) && "running".equals(item.status)) {
                    return item.callId;
                }
            }
            return "";
        }
    }

    void stop() {
        stopped = true;
        synchronized (this) {
            if (engine != null) {
                engine.cancel();
            }
            if (onStop != null) {
                onStop.run();
            }
        }
        calls.forEach(Call::cancel);
        answer(null, false);
    }

    // ------------------------------------------------------------------ permission

    PermissionDecision ask(ToolCall call, JsonObject args, java.util.function.BooleanSupplier allowed) {
        JsonObject q = new JsonObject();
        q.addProperty("tool", call.name());
        q.add("args", args);
        return ask(q, allowed);
    }

    /**
     * Asks the user something in the message box and waits. Without a "kind" the question is about
     * a tool; windows know what to show for each kind. Free mode does not answer those with a kind.
     *
     * @return what was entered (null if nothing), or empty if the user refused
     */
    java.util.Optional<JsonElement> askFor(String kind, JsonObject q) {
        q.addProperty("kind", kind);
        synchronized (asked) {
            PermissionDecision decision = ask(q, () -> false);
            return decision.allowed() ? java.util.Optional.of(entered == null ? com.google.gson.JsonNull.INSTANCE : entered)
                    : java.util.Optional.empty();
        }
    }

    private final Object asked = new Object();

    private PermissionDecision ask(JsonObject q, java.util.function.BooleanSupplier allowed) {
        if (allowed.getAsBoolean()) {
            return PermissionDecision.allow();
        }
        try {
            asking.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PermissionDecision.deny("interrupted");
        }
        try {
            CompletableFuture<Boolean> reply = new CompletableFuture<>();
            synchronized (conversation) {
                if (stopped) {
                    return PermissionDecision.deny("stopped by user");
                }
                // "Always allow" or free mode may have been chosen while this one waited.
                if (allowed.getAsBoolean()) {
                    return PermissionDecision.allow();
                }
                q.addProperty("request", REQUEST_IDS.incrementAndGet());
                String subAgent = AgentTool.currentTitle();
                if (subAgent != null) {
                    q.addProperty("subAgent", subAgent);
                }
                question = q;
                answer = reply;
                sendQuestion();
                setStatus("Waiting for permission");
            }
            events.waiting(conversation, about(q));
            boolean yes = reply.get();
            return yes ? PermissionDecision.allow() : PermissionDecision.deny(stopped ? "stopped by user" : "denied by user");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PermissionDecision.deny("interrupted");
        } catch (ExecutionException e) {
            return PermissionDecision.deny("denied");
        } finally {
            synchronized (conversation) {
                if (question != null) {
                    question = null;
                    answer = null;
                    sendQuestion();
                    setStatus("Working");
                    events.changed(conversation);
                }
            }
            asking.unlock();
        }
    }

    /** The question in a few words, for a notification. */
    private static String about(JsonObject q) {
        String kind = Args.string(q, "kind");
        return switch (kind) {
            case "" -> "Wants to use " + q.get("tool").getAsString();
            case "secret" -> "Asks you to enter " + q.get("name").getAsString();
            case "use-secret" -> "Wants to use a saved secret with " + q.get("use").getAsString();
            case "routine" -> "Wants to change your routines";
            case "access" -> "Wants to see your " + q.get("what").getAsString();
            default -> "Has a question about " + kind;
        };
    }

    /** Answers the question on screen; the tool it was about, or null if it was another one. */
    String answer(Integer request, boolean allow) {
        return answer(request, allow, null);
    }

    String answer(Integer request, boolean allow, JsonElement value) {
        synchronized (conversation) {
            if (question == null || (request != null && question.get("request").getAsInt() != request)) {
                return null;
            }
            if (request == null && allow && question.has("kind")) {
                return null; // Free mode was turned on, which does not answer this.
            }
            entered = value;
            answer.complete(allow);
            return question.has("kind") ? null : question.get("tool").getAsString();
        }
    }

    // ------------------------------------------------------------------ state for windows

    boolean isWaiting() {
        synchronized (conversation) {
            return question != null;
        }
    }

    /** With the conversation's monitor held. */
    JsonObject state() {
        JsonObject o = new JsonObject();
        o.addProperty("status", status);
        o.add("question", question);
        return o;
    }

    private void sendQuestion() {
        JsonObject data = new JsonObject();
        data.add("question", question);
        events.send("question", conversation, data);
    }

    void setStatus(String text) {
        synchronized (conversation) {
            status = text;
            JsonObject data = new JsonObject();
            data.addProperty("status", text);
            events.send("status", conversation, data);
        }
    }

    // ------------------------------------------------------------------ items

    /** Where pictures that tools show the model are kept. */
    java.nio.file.Path seen;

    @Override
    public void onToolImage(String toolCallId, String toolName, String dataUrl) {
        String path = FilePreviews.keep(seen, dataUrl);
        synchronized (conversation) {
            int index = tool(toolCallId);
            if (path != null && index >= 0) {
                Item item = conversation.items.get(index);
                item.images = item.images == null ? new ArrayList<>() : new ArrayList<>(item.images);
                item.images.add(path);
                set(index);
            }
        }
    }

    private int add(Item item) {
        conversation.items.add(item);
        int index = conversation.items.size() - 1;
        JsonObject data = new JsonObject();
        data.addProperty("index", index);
        data.add("item", gson.toJsonTree(item));
        events.send("item.add", conversation, data);
        return index;
    }

    private void append(int index, String field, String text) {
        JsonObject data = new JsonObject();
        data.addProperty("index", index);
        data.addProperty("field", field);
        data.addProperty("text", text);
        events.send("item.append", conversation, data);
    }

    private void set(int index) {
        JsonObject data = new JsonObject();
        data.addProperty("index", index);
        data.add("item", gson.toJsonTree(conversation.items.get(index)));
        events.send("item.set", conversation, data);
    }

    /** The call's item: the newest, since some servers number calls from zero in every response. */
    private int tool(String callId) {
        for (int i = conversation.items.size() - 1; i >= 0; i--) {
            Item item = conversation.items.get(i);
            if (Item.TOOL.equals(item.type) && callId != null && callId.equals(item.callId)) {
                return i;
            }
        }
        return -1;
    }

    private int assistant() {
        if (assistant < 0) {
            Item item = Item.of(Item.ASSISTANT);
            item.content = "";
            assistant = add(item);
        }
        return assistant;
    }

    private void endThinking() {
        if (thinkingSince != 0 && assistant >= 0) {
            Item item = conversation.items.get(assistant);
            item.thoughtMs = Math.max(1, System.currentTimeMillis() - thinkingSince);
            set(assistant);
        }
        thinkingSince = 0;
    }

    private void endAssistant() {
        endThinking();
        assistant = -1;
    }

    private void addUser(String text, List<String> files) {
        endAssistant();
        Item item = Item.of(Item.USER);
        item.content = text;
        item.attachments = files == null || files.isEmpty() ? null : new ArrayList<>(files);
        add(item);
        stepStart = conversation.items.size();
        events.changed(conversation);
    }

    void addError(String message) {
        synchronized (conversation) {
            failed = true;
            endAssistant();
            Item item = Item.of(Item.ERROR);
            item.content = message;
            add(item);
            events.changed(conversation);
        }
    }

    /** The run is over: nothing stays marked as going on. */
    void finish() {
        synchronized (conversation) {
            endAssistant();
            for (int i = 0; i < conversation.items.size(); i++) {
                Item item = conversation.items.get(i);
                if ("running".equals(item.status) || "running".equals(item.agentState)) {
                    item.status = "running".equals(item.status) ? "stopped" : item.status;
                    item.agentState = item.agentState == null ? null : "stopped";
                    set(i);
                }
            }
            conversation.updatedAt = System.currentTimeMillis();
            events.changed(conversation);
        }
    }

    // ------------------------------------------------------------------ what the engine reports

    /** Shown at once, before servers are asked anything. */
    void showPrompt() {
        synchronized (conversation) {
            addUser(shownPrompt, attachments);
        }
    }

    @Override
    public void onSteerMessage(String from, String text) {
        if ("user".equals(from)) {
            synchronized (conversation) {
                unread.poll();
                addUser(text, null); // Shown where the agent read it.
            }
        }
    }

    @Override
    public void onStep(int step) {
        synchronized (conversation) {
            endAssistant();
            stepStart = conversation.items.size();
        }
    }

    @Override
    public void onReasoningDelta(String delta) {
        synchronized (conversation) {
            Item item = conversation.items.get(assistant());
            if (thinkingSince == 0) {
                thinkingSince = System.currentTimeMillis();
            }
            item.reasoning = (item.reasoning == null ? "" : item.reasoning) + delta;
            append(assistant, "reasoning", delta);
        }
    }

    @Override
    public void onAssistantTextDelta(String delta) {
        if (delta.isEmpty()) {
            return;
        }
        synchronized (conversation) {
            Item item = conversation.items.get(assistant());
            endThinking();
            item.content += delta;
            append(assistant, "content", delta);
        }
    }

    @Override
    public void onToolCallStart(String id, String name) {
        synchronized (conversation) {
            endAssistant();
            addTool(id, name);
        }
    }

    private int addTool(String id, String name) {
        Item item = Item.of(Item.TOOL);
        item.callId = id;
        item.name = name;
        item.status = "running";
        return add(item);
    }

    @Override
    public void onToolCallArgsComplete(String id, String toolName, String args) {
        synchronized (conversation) {
            int index = tool(id);
            if (index < stepStart) {
                index = addTool(id, toolName);
            }
            conversation.items.get(index).name = toolName;
            conversation.items.get(index).args = args;
            set(index);
        }
    }

    @Override
    public void onCommandOutput(String id, String toolName, String delta) {
        synchronized (conversation) {
            int index = tool(id);
            if (index < 0) {
                return;
            }
            Item item = conversation.items.get(index);
            int have = item.output == null ? 0 : item.output.length();
            if (have >= MAX_OUTPUT) {
                return;
            }
            String text = have + delta.length() > MAX_OUTPUT ? delta.substring(0, MAX_OUTPUT - have) + "\n…" : delta;
            item.output = (item.output == null ? "" : item.output) + text;
            append(index, "output", text);
        }
    }

    @Override
    public void onCommandErrorOutput(String id, String toolName, String delta) {
        onCommandOutput(id, toolName, delta);
    }

    @Override
    public void onToolResult(String id, String toolName, String result) {
        synchronized (conversation) {
            int index = tool(id);
            if (index < 0) {
                return;
            }
            Item item = conversation.items.get(index);
            String text = result == null ? "" : result;
            item.result = text.length() > MAX_RESULT ? text.substring(0, MAX_RESULT) + "\n…" : text;
            item.status = text.startsWith("Permission denied") ? "denied"
                    : text.startsWith("Error:") || text.startsWith("Blocked") ? "error" : "done";
            set(index);
            events.changed(conversation);
        }
    }

    void subAgentState(String callId, String agentId, String state) {
        synchronized (conversation) {
            int index = tool(callId);
            if (index >= 0) {
                conversation.items.get(index).agentId = agentId;
                conversation.items.get(index).agentState = state;
                set(index);
            }
        }
    }

    @Override
    public void onComplete(String finalContent) {
        synchronized (conversation) {
            boolean streamed = assistant >= 0 && !conversation.items.get(assistant).content.isEmpty();
            endAssistant();
            if (!streamed && !CANCELLED.equals(finalContent) && !compactOnly) {
                // Why it ended without an answer (a loop, an empty response).
                Item item = Item.of(Item.ASSISTANT);
                item.content = finalContent;
                add(item);
            }
        }
    }

    @Override
    public void onRetry(int attempt, int maxAttempts, long delayMs, Throwable error) {
        if (stopped) {
            return;
        }
        synchronized (conversation) {
            // What the failed attempt streamed comes again.
            assistant = -1;
            thinkingSince = 0;
            if (conversation.items.size() > stepStart) {
                conversation.items.subList(stepStart, conversation.items.size()).clear();
                JsonObject data = new JsonObject();
                data.addProperty("from", stepStart);
                events.send("item.truncate", conversation, data);
            }
            long seconds = Math.max(1, Math.round(delayMs / 1000.0));
            setStatus("Can't reach the model server, retrying in " + seconds + "s (" + attempt + "/" + maxAttempts + ")");
        }
    }

    @Override
    public void onGenerationStats(double tokensPerSecond, long outputTokens) {
        JsonObject data = new JsonObject();
        data.addProperty("tokensPerSecond", tokensPerSecond);
        synchronized (conversation) {
            events.send("speed", conversation, data);
            if (question == null) {
                setStatus("Working");
            }
        }
    }

    @Override
    public void onContextUsage(long usedTokens, long contextWindow, boolean exact) {
        JsonObject data = new JsonObject();
        data.addProperty("used", usedTokens);
        data.addProperty("window", contextWindow);
        synchronized (conversation) {
            events.send("usage", conversation, data);
        }
    }

    @Override
    public void onCompactionStart(long tokensBefore, boolean automatic) {
        synchronized (conversation) {
            endAssistant();
            Item item = Item.of(Item.COMPACTION);
            item.status = "running";
            item.name = automatic ? "Context almost full, compacting…" : "Compacting context…";
            compaction = add(item);
            setStatus("Compacting context…");
        }
    }

    @Override
    public void onCompactionComplete(long tokensBefore, long tokensAfter, String summary) {
        endCompaction("done", "Context compacted · " + tokens(tokensBefore) + " → " + tokens(tokensAfter) + " tokens", summary);
    }

    @Override
    public void onCompactionFailed(String message) {
        endCompaction("error", message, null);
    }

    private void endCompaction(String state, String text, String summary) {
        synchronized (conversation) {
            Item item = conversation.items.get(compaction);
            item.status = state;
            item.name = text;
            item.content = summary;
            set(compaction);
            stepStart = conversation.items.size();
            events.changed(conversation);
            setStatus("Working");
        }
    }

    private static String tokens(long n) {
        return n < 1000 ? String.valueOf(n) : Math.round(n / 100.0) / 10.0 + "k";
    }
}
