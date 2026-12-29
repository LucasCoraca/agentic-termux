package com.termux.agent.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.context.ContextCompactor;
import com.termux.agent.core.context.TokenEstimator;
import com.termux.agent.core.llm.LlmClient;
import com.termux.agent.core.llm.LlmException;
import com.termux.agent.core.llm.LlmRequest;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.llm.LlmStreamListener;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.permission.AlwaysAllowPermission;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.permission.ToolPermission;
import com.termux.agent.core.session.Session;
import com.termux.agent.core.tool.CommandOutputListener;
import com.termux.agent.core.tool.CommandRunner;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AgentEngine {

    private static final String EMPTY_RESPONSE_PLACEHOLDER = "(the model returned an empty response)";
    /** Text of the user message that carries tool screenshots; see {@link Session#stripImages}. */
    public static final String TOOL_IMAGES_NOTE = "[Images from the tool calls above]";
    static final String LOOP_STOPPED = "Stopped: the model kept repeating the same tool calls after being told it was in a loop.";

    private final AgentConfig config;
    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final CommandRunner commandRunner;
    private final ToolPermission permission;
    private final Session session;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private boolean autoCompactFailed;
    /** Images tools attached during the current step, sent after its tool results. */
    private final List<String> stepImages = new ArrayList<>();

    public AgentEngine(
            AgentConfig config,
            LlmClient llmClient,
            ToolRegistry toolRegistry,
            CommandRunner commandRunner,
            ToolPermission permission) {
        this(config, llmClient, toolRegistry, commandRunner, permission, new Session());
    }

    public AgentEngine(
            AgentConfig config,
            LlmClient llmClient,
            ToolRegistry toolRegistry,
            CommandRunner commandRunner,
            ToolPermission permission,
            Session session) {
        this.config = config;
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.commandRunner = commandRunner;
        this.permission = permission == null ? new AlwaysAllowPermission() : permission;
        this.session = session == null ? new Session() : session;
    }

    private java.util.function.Function<java.io.File, String> imageLoader;

    /** How tools turn image files into data: URLs (the app downsizes them); null sends files as is. */
    public void setImageLoader(java.util.function.Function<java.io.File, String> loader) {
        this.imageLoader = loader;
    }

    private com.termux.agent.core.tool.SecretStore secrets;

    /**
     * The user's saved secrets. With it, {@code {{secret:NAME}}} in a tool's arguments is replaced
     * by the value when the tool runs, and values are hidden in what tools return.
     */
    public void setSecrets(com.termux.agent.core.tool.SecretStore secrets) {
        this.secrets = secrets;
    }

    private com.termux.agent.core.tool.PdfPages pdfPages;

    /** How read draws PDF pages for models with image input; null if it can't. */
    public void setPdfPages(com.termux.agent.core.tool.PdfPages pages) {
        this.pdfPages = pages;
    }

    /**
     * A fresh engine for a sub-agent: the same model, tools (without the agent tool, so it can't
     * start more), command runner and permission prompts, with its own empty session.
     */
    /** Told when sub-agents start and end, so the app can give each its own resources. */
    public interface SubAgentHooks {
        void onSubAgentStart(String id, String title);

        void onSubAgentEnd(String id);

        /**
         * A sub-agent started or ended: {@code state} is one of the {@link SubAgents} states, and
         * {@code callId} the agent tool call that started it.
         */
        default void onSubAgentState(String id, String title, String callId, String state) {
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger SUB_AGENT_IDS = new java.util.concurrent.atomic.AtomicInteger();
    private SubAgentHooks subAgentHooks;
    /** Null for a main agent; set on sub-agents. */
    private String agentId;

    public void setSubAgentHooks(SubAgentHooks hooks) {
        this.subAgentHooks = hooks;
    }

    SubAgentHooks subAgentHooks() {
        return subAgentHooks;
    }

    /** This agent's sub-agents; the app watches, messages and stops them through it. */
    public synchronized SubAgents subAgents() {
        if (subAgents == null) {
            subAgents = new SubAgents(this);
        }
        return subAgents;
    }

    private volatile SubAgents subAgents;
    /** Messages sent to this agent while it works, as {from, text}. */
    private final java.util.Queue<String[]> inbox = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /**
     * Gives the agent a message while it works. It reads it before its next step, or, if it was
     * about to finish, goes on working with it. {@code from} says who sent it ("user", "main agent").
     */
    public void steer(String from, String text) {
        if (text != null && !text.trim().isEmpty()) {
            inbox.add(new String[] {from == null || from.isEmpty() ? "user" : from, text.trim()});
        }
    }

    static String steerText(String from, String text) {
        return "[Message from the " + from + "]\n" + text;
    }

    /**
     * Adds what arrived while the agent worked to the conversation: messages sent to it, and its
     * background sub-agents' reports and loop warnings. Returns whether there was anything.
     */
    private boolean takeMessages(LoopDetector loops, AgentListener listener) {
        boolean any = false;
        String[] m;
        while ((m = inbox.poll()) != null) {
            session.addUserText(steerText(m[0], m[1]));
            listener.onSteerMessage(m[0], m[1]);
            // New instructions: what it repeated before no longer says it is stuck.
            loops.reset();
            any = true;
        }
        SubAgents subs = subAgents;
        if (subs != null) {
            for (String notice : subs.takeNotices()) {
                session.addUserText(notice);
                any = true;
            }
        }
        return any;
    }

    /** Null for a main agent, "sub-N" for a sub-agent. */
    public String agentId() {
        return agentId;
    }

    /** A finished sub-agent goes back to work: the app gives it its resources again. */
    void subAgentStarted(String title) {
        if (agentId != null && subAgentHooks != null) {
            subAgentHooks.onSubAgentStart(agentId, title);
        }
    }

    /** Ends a sub-agent made by {@link #newSubAgent(String)}: the app frees what it gave it. */
    public void finishSubAgent() {
        if (agentId != null && subAgentHooks != null) {
            subAgentHooks.onSubAgentEnd(agentId);
        }
    }

    public AgentEngine newSubAgent(String title) {
        ToolRegistry tools = new ToolRegistry();
        for (Tool tool : toolRegistry.tools()) {
            String name = tool.spec().name();
            if (!com.termux.agent.core.tool.AgentTool.NAME.equals(name)
                    && !com.termux.agent.core.tool.SubAgentsTool.NAME.equals(name)) {
                tools.add(tool);
            }
        }
        String prompt = config.systemPrompt() == null ? "" : config.systemPrompt().trim();
        prompt = (prompt.isEmpty() ? "" : prompt + "\n\n") + com.termux.agent.core.tool.AgentTool.SUB_AGENT_PROMPT;
        AgentEngine child = new AgentEngine(config.toBuilder().systemPrompt(prompt).build(),
                llmClient, tools, commandRunner, permission, new Session());
        child.imageLoader = imageLoader;
        child.pdfPages = pdfPages;
        child.secrets = secrets;
        child.agentId = "sub-" + SUB_AGENT_IDS.incrementAndGet();
        child.subAgentHooks = subAgentHooks;
        if (subAgentHooks != null) {
            subAgentHooks.onSubAgentStart(child.agentId, title == null || title.isEmpty() ? "Sub-agent" : title);
        }
        return child;
    }

    public Session session() {
        return session;
    }

    public void cancel() {
        cancelled.set(true);
        SubAgents subs = subAgents;
        if (subs != null) {
            subs.stopAll();
        }
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public String run(String userPrompt, AgentListener listener) {
        return run(userPrompt, null, listener);
    }

    /** Runs with images attached to the user message (data: or https: URLs). */
    public String run(String userPrompt, java.util.List<String> images, AgentListener listener) {
        try {
            return runLoop(userPrompt, images, listener);
        } finally {
            // Nothing is left to read their reports: sub-agents still working end with the run.
            SubAgents subs = subAgents;
            if (subs != null) {
                subs.stopAll();
            }
        }
    }

    private String runLoop(String userPrompt, java.util.List<String> images, AgentListener listener) {
        AgentListener safeListener = listener == null ? new AgentListener() {
        } : listener;
        cancelled.set(false);
        autoCompactFailed = false;
        session.add(images == null || images.isEmpty() ? Message.user(userPrompt) : Message.user(userPrompt, images));
        safeListener.onUserMessage(userPrompt);
        LoopDetector loops = new LoopDetector(config.maxRepeatedToolCalls());
        String finalContent = "";
        boolean emptyRetried = false;
        int maxSteps = config.maxSteps();
        for (int step = 1; maxSteps <= 0 || step <= maxSteps; step++) {
            if (cancelled.get()) {
                return stopCancelled(safeListener);
            }
            safeListener.onStep(step);
            if (cancelled.get()) {
                return stopCancelled(safeListener);
            }
            takeMessages(loops, safeListener);
            LlmResponse response;
            int sentCount;
            try {
                maybeAutoCompact(safeListener);
                boolean retried = false;
                int failures = 0;
                while (true) {
                    List<Message> sent = session.messages();
                    sentCount = sent.size();
                    try {
                        response = llmClient.chat(buildRequest(sent), streamListener(safeListener));
                        break;
                    } catch (CancelledException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        // The provider rejected the request for being too long: compact and
                        // retry once instead of failing the run.
                        if (!retried && isContextOverflow(e) && compact(safeListener, true)) {
                            retried = true;
                            continue;
                        }
                        // Server unreachable, timed out, overloaded or rate limited: wait and
                        // try again instead of failing the whole run.
                        if (e instanceof LlmException && ((LlmException) e).isRetryable()
                                && !isContextOverflow(e) && failures < config.maxRetries()) {
                            failures++;
                            long delay = retryDelayMs(config.retryBaseDelayMs(), failures, ((LlmException) e).retryAfterMs());
                            safeListener.onRetry(failures, config.maxRetries(), delay, e);
                            sleepUnlessCancelled(delay);
                            continue;
                        }
                        safeListener.onError(e);
                        throw e;
                    }
                }
            } catch (CancelledException e) {
                return stopCancelled(safeListener);
            }
            if (response == null) {
                throw new IllegalStateException("llm client returned null response");
            }
            if (response.inputTokens() > 0) {
                session.recordPromptTokens(response.inputTokens(), sentCount);
            }
            if (response.tokensPerSecond() > 0) {
                safeListener.onGenerationStats(response.tokensPerSecond(), response.outputTokens());
            }
            if (response.content().isEmpty() && !response.hasToolCalls()) {
                if (step > 1 && !emptyRetried) {
                    // In the middle of the work (after tool results or a message) a model now and
                    // then answers with nothing; asking again usually gets the real answer.
                    emptyRetried = true;
                    continue;
                }
                // Storing an assistant message with neither content nor tool calls makes the
                // next request invalid ("Assistant message must contain either 'content' or
                // 'tool_calls'"). Record a placeholder so the session stays valid.
                session.add(Message.assistant(EMPTY_RESPONSE_PLACEHOLDER, null));
                reportUsage(safeListener, response.inputTokens() > 0);
                safeListener.onComplete(EMPTY_RESPONSE_PLACEHOLDER);
                return EMPTY_RESPONSE_PLACEHOLDER;
            }
            session.add(Message.assistant(response.content(), response.toolCalls()));
            reportUsage(safeListener, response.inputTokens() > 0);
            finalContent = response.content();
            if (!response.hasToolCalls()) {
                // Before finishing: read a message that just arrived, and wait for sub-agents
                // still working in the background, whose reports the model has yet to see.
                boolean more = false;
                while (!cancelled.get()) {
                    SubAgents subs = subAgents;
                    boolean working = subs != null && subs.hasRunningBackground();
                    if (!inbox.isEmpty() || (subs != null && subs.hasNotices())) {
                        more = true;
                        break;
                    }
                    if (!working) {
                        break;
                    }
                    subs.awaitNotice(200);
                }
                if (cancelled.get()) {
                    return stopCancelled(safeListener);
                }
                if (more) {
                    continue;
                }
                safeListener.onComplete(finalContent);
                return finalContent;
            }
            List<ToolCall> calls = response.toolCalls();
            synchronized (stepImages) {
                stepImages.clear();
            }
            for (int i = 0; i < calls.size(); i++) {
                ToolCall call = calls.get(i);
                if (cancelled.get()) {
                    return stopCancelled(safeListener);
                }
                int batchEnd = i;
                while (batchEnd < calls.size() && com.termux.agent.core.tool.AgentTool.NAME.equals(calls.get(batchEnd).name())) {
                    batchEnd++;
                }
                if (batchEnd - i >= 2) {
                    // Sub-agents asked for in the same response work at the same time.
                    String stopped = runSubAgentsTogether(calls, i, batchEnd, loops, safeListener);
                    if (stopped != null) {
                        return stopped;
                    }
                    i = batchEnd - 1;
                    continue;
                }
                safeListener.onToolCallArgsComplete(call.id(), call.name(), call.arguments());
                String key = LoopDetector.key(call.name(), call.arguments());
                LoopDetector.Verdict verdict = loops.check(key);
                if (verdict == LoopDetector.Verdict.STOP) {
                    safeListener.onLoopDetected("stopped", call.name());
                    return stopLooping(calls, i, safeListener);
                }
                String result;
                if (verdict == LoopDetector.Verdict.BLOCK) {
                    safeListener.onLoopDetected("blocked", call.name());
                    result = loops.blockedMessage();
                } else {
                    result = executeTool(call, safeListener);
                    String warning = loops.record(key, call.name(), result);
                    if (warning != null) {
                        safeListener.onLoopDetected("warning", call.name());
                        result += warning;
                    }
                }
                session.add(Message.toolResult(call.id(), result));
                safeListener.onToolResult(call.id(), call.name(), result);
            }
            addStepImages();
        }
        String stopped = "Stopped: max steps reached";
        session.add(Message.assistant(stopped, null));
        safeListener.onComplete(stopped);
        return stopped;
    }

    /**
     * Runs calls {@code from..to-1} (all sub-agents) at once, each on its own thread, then records
     * their results in order. Returns the run's final text if it had to stop, else null.
     */
    private String runSubAgentsTogether(List<ToolCall> calls, int from, int to, LoopDetector loops, AgentListener listener) {
        int n = to - from;
        String[] keys = new String[n];
        final String[] results = new String[n];
        for (int k = 0; k < n; k++) {
            ToolCall call = calls.get(from + k);
            listener.onToolCallArgsComplete(call.id(), call.name(), call.arguments());
            keys[k] = LoopDetector.key(call.name(), call.arguments());
            LoopDetector.Verdict verdict = loops.check(keys[k]);
            if (verdict == LoopDetector.Verdict.STOP) {
                return stopLooping(calls, from, listener);
            }
            if (verdict == LoopDetector.Verdict.BLOCK) {
                results[k] = loops.blockedMessage();
                keys[k] = null;
            }
        }
        List<Thread> threads = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            if (results[k] != null) {
                continue;
            }
            final int index = k;
            final ToolCall call = calls.get(from + k);
            Thread t = new Thread(() -> {
                try {
                    results[index] = executeTool(call, listener);
                } catch (RuntimeException e) {
                    results[index] = "Error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
                }
            }, "sub-agent-" + (k + 1));
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                // Stop everything; the sub-agents see the cancel and end quickly.
                cancel();
                Thread.currentThread().interrupt();
                try {
                    t.join(5000);
                } catch (InterruptedException ignored) {
                    // Give up waiting.
                }
            }
        }
        for (int k = 0; k < n; k++) {
            ToolCall call = calls.get(from + k);
            String result = results[k] == null ? "Error: the sub-agent did not finish" : results[k];
            if (keys[k] != null) {
                String warning = loops.record(keys[k], call.name(), result);
                if (warning != null) {
                    result += warning;
                }
            }
            session.add(Message.toolResult(call.id(), result));
            listener.onToolResult(call.id(), call.name(), result);
        }
        return null;
    }

    /** Compacts the conversation on request (e.g. a "/compact" command). */
    public String compactNow(AgentListener listener) {
        AgentListener safeListener = listener == null ? new AgentListener() {
        } : listener;
        cancelled.set(false);
        String result;
        try {
            result = compact(safeListener, false) ? "Context compacted" : "Context not compacted";
        } catch (CancelledException e) {
            result = "Stopped by user";
        }
        safeListener.onComplete(result);
        return result;
    }

    /** Estimated tokens the conversation would occupy in the next request. */
    public long estimateContextTokens() {
        return TokenEstimator.session(session,
                TokenEstimator.text(systemText()) + TokenEstimator.tools(toolRegistry.specs()));
    }

    private void maybeAutoCompact(AgentListener listener) {
        long used = estimateContextTokens();
        int window = config.contextWindow();
        listener.onContextUsage(used, window, false);
        if (window <= 0 || autoCompactFailed || used < (long) (window * config.compactThreshold())) {
            return;
        }
        if (!compact(listener, true)) {
            // Do not retry (and fail again) on every step of this run.
            autoCompactFailed = true;
        }
    }

    private boolean compact(AgentListener listener, boolean automatic) {
        long before = estimateContextTokens();
        listener.onCompactionStart(before, automatic);
        ContextCompactor.Result result;
        try {
            result = new ContextCompactor(llmClient).compact(
                    config.model(),
                    config.extraBody(),
                    session.id(),
                    session.summary(),
                    session.messages(),
                    config.contextWindow(),
                    new LlmStreamListener() {
                        @Override
                        public void onTextDelta(String delta) {
                            checkCancelled();
                        }

                        @Override
                        public void onReasoningDelta(String delta) {
                            checkCancelled();
                        }
                    });
        } catch (CancelledException e) {
            listener.onCompactionFailed("Stopped by user");
            throw e;
        } catch (RuntimeException e) {
            listener.onCompactionFailed(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return false;
        }
        if (result == null) {
            listener.onCompactionFailed("Nothing to compact yet");
            return false;
        }
        session.compact(result.summary, result.remaining);
        long after = estimateContextTokens();
        listener.onCompactionComplete(before, after, result.summary);
        listener.onContextUsage(after, config.contextWindow(), false);
        return true;
    }

    private void reportUsage(AgentListener listener, boolean exact) {
        listener.onContextUsage(estimateContextTokens(), config.contextWindow(), exact);
    }

    private String systemText() {
        String prompt = config.systemPrompt() == null ? "" : config.systemPrompt().trim();
        String summary = session.summary();
        if (summary.isEmpty()) {
            return prompt;
        }
        return (prompt.isEmpty() ? "" : prompt + "\n\n")
                + "## Summary of the earlier conversation (compacted)\n" + summary;
    }

    private LlmRequest buildRequest(List<Message> sessionMessages) {
        List<Message> messages = new ArrayList<>(sessionMessages.size() + 1);
        String system = systemText();
        if (!system.isEmpty()) {
            messages.add(Message.system(system));
        }
        messages.addAll(sessionMessages);
        return new LlmRequest(
                config.model(),
                messages,
                toolRegistry.specs(),
                config.temperature(),
                "auto",
                config.extraBody(),
                session.id());
    }

    private LlmStreamListener streamListener(AgentListener listener) {
        return new LlmStreamListener() {
            @Override
            public void onTextDelta(String delta) {
                checkCancelled();
                listener.onAssistantTextDelta(delta);
            }

            @Override
            public void onReasoningDelta(String delta) {
                checkCancelled();
                listener.onReasoningDelta(delta);
            }

            @Override
            public void onToolCallStart(String id, String name) {
                checkCancelled();
                listener.onToolCallStart(id, name);
            }

            @Override
            public void onToolCallArgsDelta(String id, String argsDelta) {
                checkCancelled();
                listener.onToolCallArgsDelta(id, argsDelta);
            }
        };
    }

    static boolean isContextOverflow(Throwable error) {
        String msg = error.getMessage();
        if (msg == null) {
            return false;
        }
        msg = msg.toLowerCase(Locale.ROOT);
        return msg.contains("context length") || msg.contains("context_length")
                || msg.contains("maximum context") || msg.contains("context window")
                || msg.contains("exceed_context") || msg.contains("exceeds the context")
                || msg.contains("prompt is too long") || msg.contains("too many tokens")
                || msg.contains("reduce the length") || msg.contains("input is too long") || msg.contains("context size")
                || msg.contains("exceeds the available context");
    }

    private String stopCancelled(AgentListener listener) {
        String stopped = "Stopped by user";
        session.add(Message.assistant(stopped, null));
        listener.onComplete(stopped);
        return stopped;
    }

    /**
     * Ends a run whose model kept making calls that were blocked as a loop. Every remaining tool
     * call still gets a result, since the API rejects tool calls without one on the next request.
     */
    private String stopLooping(List<ToolCall> calls, int from, AgentListener listener) {
        String skipped = "Not executed: the run was stopped because the same calls kept repeating.";
        for (int i = from; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            session.add(Message.toolResult(call.id(), skipped));
            listener.onToolResult(call.id(), call.name(), skipped);
        }
        String stopped = LOOP_STOPPED;
        session.add(Message.assistant(stopped, null));
        listener.onComplete(stopped);
        return stopped;
    }

    /**
     * Tool results are text-only in the OpenAI API, so screenshots go in a user message after
     * them. Older screenshots lose their image so they do not fill the context.
     */
    private void addStepImages() {
        List<String> images;
        synchronized (stepImages) {
            if (stepImages.isEmpty()) {
                return;
            }
            images = new ArrayList<>(stepImages);
            stepImages.clear();
        }
        session.stripImages(TOOL_IMAGES_NOTE);
        session.add(Message.user(TOOL_IMAGES_NOTE, images));
    }

    private String executeTool(ToolCall call, AgentListener listener) {
        JsonObject args;
        try {
            args = JsonParser.parseString(call.arguments()).getAsJsonObject();
        } catch (Exception e) {
            return "Error: invalid tool arguments: " + e.getMessage();
        }
        PermissionDecision decision = permission.check(call, args);
        if (!decision.allowed()) {
            return "Permission denied: " + decision.reason();
        }
        Tool tool = toolRegistry.get(call.name());
        if (tool == null) {
            return "Error: unknown tool: " + call.name();
        }
        final com.termux.agent.core.tool.SecretStore secrets = this.secrets;
        CommandOutputListener outputListener = new CommandOutputListener() {
            @Override
            public void onOutput(String delta) {
                listener.onCommandOutput(call.id(), call.name(), com.termux.agent.core.tool.Secrets.redact(delta, secrets));
            }

            @Override
            public void onError(String delta) {
                listener.onCommandErrorOutput(call.id(), call.name(), com.termux.agent.core.tool.Secrets.redact(delta, secrets));
            }
        };
        if (secrets != null && fillsSecrets(call.name())
                && !com.termux.agent.core.tool.Secrets.used(call.arguments()).isEmpty()) {
            try {
                if ("shell".equals(call.name()) && args.has("command") && args.get("command").isJsonPrimitive()) {
                    JsonObject filled = args.deepCopy();
                    filled.addProperty("command", com.termux.agent.core.tool.Secrets.resolveShell(
                            args.get("command").getAsString(), secrets));
                    args = filled;
                } else {
                    args = com.termux.agent.core.tool.Secrets.resolve(args, secrets);
                }
            } catch (IllegalArgumentException e) {
                return "Error: " + e.getMessage();
            }
        }
        try {
            ToolContext context = new ToolContext(config.workingDir(), config.extraDirs(), commandRunner, outputListener, cancelled::get)
                    .withImages(config.vision(), image -> {
                        synchronized (stepImages) {
                            stepImages.add(image);
                        }
                        listener.onToolImage(call.id(), call.name(), image);
                    })
                    .withImageLoader(imageLoader)
                    .withPdfPages(pdfPages)
                    .withSubAgents(agentId == null ? subAgents() : null)
                    .withSecrets(secrets)
                    .withCallId(call.id())
                    .withAgentId(agentId);
            return hideSecrets(tool.execute(args, context), secrets);
        } catch (Exception e) {
            return hideSecrets("Error: " + e.getClass().getSimpleName() + ": " + e.getMessage(), secrets);
        }
    }

    /**
     * Runs a tool for a caller other than this engine (Claude Code, through MCP), with the same
     * handling of saved secrets: placeholders are filled in on the way in and the values are taken
     * out of what comes back.
     *
     * @param context made by the caller; give it the secrets too
     */
    public static String runStandalone(Tool tool, ToolCall call, JsonObject args, ToolContext context,
                                       com.termux.agent.core.tool.SecretStore secrets) {
        if (secrets != null && fillsSecrets(call.name())
                && !com.termux.agent.core.tool.Secrets.used(call.arguments()).isEmpty()) {
            try {
                if ("shell".equals(call.name()) && args.has("command") && args.get("command").isJsonPrimitive()) {
                    JsonObject filled = args.deepCopy();
                    filled.addProperty("command", com.termux.agent.core.tool.Secrets.resolveShell(
                            args.get("command").getAsString(), secrets));
                    args = filled;
                } else {
                    args = com.termux.agent.core.tool.Secrets.resolve(args, secrets);
                }
            } catch (IllegalArgumentException e) {
                return "Error: " + e.getMessage();
            }
        }
        try {
            return hideSecrets(tool.execute(args, context), secrets);
        } catch (Exception e) {
            return hideSecrets("Error: " + e.getClass().getSimpleName() + ": " + e.getMessage(), secrets);
        }
    }

    static final String SECRET_HIDDEN_NOTE = "\n[A secret's value was in this result. It was used as given; it is"
            + " shown to you as its {{secret:NAME}} placeholder because you are never shown the value.]";

    /** A tool result without secret values; says so when one was there, so the model is not misled. */
    private static String hideSecrets(String result, com.termux.agent.core.tool.SecretStore secrets) {
        String hidden = com.termux.agent.core.tool.Secrets.redact(result, secrets);
        return hidden == null || hidden.equals(result) ? hidden : hidden + SECRET_HIDDEN_NOTE;
    }

    /** Tools whose arguments go to another model keep the placeholder: that agent fills it in itself. */
    private static boolean fillsSecrets(String tool) {
        return !com.termux.agent.core.tool.AgentTool.NAME.equals(tool)
                && !com.termux.agent.core.tool.SubAgentsTool.NAME.equals(tool)
                && !com.termux.agent.core.tool.SecretsTool.NAME.equals(tool);
    }

    /** base, 2x, 4x, 8x, then 15x (2s → 2, 4, 8, 16, 30s); a longer Retry-After (max 2 min) wins. */
    static long retryDelayMs(long base, int attempt, long retryAfterMs) {
        long backoff = Math.min(base * 15, base << Math.min(attempt - 1, 4));
        return Math.max(backoff, Math.min(retryAfterMs, 120_000L));
    }

    /** Sleeps in small steps so Stop takes effect during the wait. */
    private void sleepUnlessCancelled(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            checkCancelled();
            try {
                Thread.sleep(Math.min(200, Math.max(1, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancelledException();
            }
        }
        checkCancelled();
    }

    private void checkCancelled() {
        if (cancelled.get()) {
            throw new CancelledException();
        }
    }

    private static final class CancelledException extends RuntimeException {
        CancelledException() {
            super("cancelled");
        }
    }
}
