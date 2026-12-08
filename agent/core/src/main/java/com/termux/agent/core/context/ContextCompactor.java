package com.termux.agent.core.context;

import com.google.gson.JsonObject;
import com.termux.agent.core.llm.LlmClient;
import com.termux.agent.core.llm.LlmRequest;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.llm.LlmStreamListener;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.Role;
import com.termux.agent.core.message.ToolCall;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shrinks a conversation by asking the model to summarize older messages and keeping only the
 * most recent turns verbatim.
 */
public final class ContextCompactor {

    /** Share of the context window kept verbatim after compaction. */
    static final double KEEP_RECENT_SHARE = 0.25;
    /** Tool results longer than this are trimmed when they have to be kept or summarized. */
    static final int MAX_TOOL_RESULT_CHARS = 4000;
    static final int TRANSCRIPT_TOOL_RESULT_CHARS = 1500;
    static final int TRANSCRIPT_ARGS_CHARS = 800;

    static final String CONTINUE_PROMPT =
            "(Earlier messages were compacted into the summary in the system prompt.) "
                    + "Continue with the current task.";

    private static final String SUMMARY_SYSTEM_PROMPT =
            "You compress agent conversations so work can continue in a fresh context. "
                    + "Write a dense summary in Markdown that preserves: the user's goals and "
                    + "explicit instructions; decisions made; files, paths, commands and their "
                    + "important results; errors hit and how they were resolved; and what is still "
                    + "pending or was in progress. Do not invent details. Output only the summary.";

    public static final class Result {
        public final String summary;
        public final List<Message> remaining;

        Result(String summary, List<Message> remaining) {
            this.summary = summary;
            this.remaining = remaining;
        }
    }

    private final LlmClient llmClient;

    public ContextCompactor(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    /**
     * Compacts {@code messages}. Returns null when there is nothing old enough to summarize.
     *
     * @param listener receives the summary request's stream events (used for cancellation)
     */
    public Result compact(
            String model,
            JsonObject extraBody,
            String sessionId,
            String previousSummary,
            List<Message> messages,
            int contextWindow,
            LlmStreamListener listener) {
        int window = contextWindow > 0 ? contextWindow : 32_000;
        int split = chooseSplit(messages, (long) (window * KEEP_RECENT_SHARE));
        if (split <= 0) {
            List<Message> trimmed = trimToolResults(messages);
            return trimmed.equals(messages) ? null : new Result(previousSummary, trimmed);
        }
        List<Message> head = messages.subList(0, split);
        List<Message> tail = messages.subList(split, messages.size());

        String transcript = transcript(head, (long) window * 2); // ~half the window in chars/4
        StringBuilder user = new StringBuilder();
        if (previousSummary != null && !previousSummary.isEmpty()) {
            user.append("Summary of even earlier conversation:\n").append(previousSummary).append("\n\n");
        }
        user.append("Conversation to summarize:\n").append(transcript)
                .append("\n\nWrite the updated summary covering everything above.");

        List<Message> request = new ArrayList<>();
        request.add(Message.system(SUMMARY_SYSTEM_PROMPT));
        request.add(Message.user(user.toString()));
        LlmResponse response = llmClient.chat(
                new LlmRequest(model, request, Collections.emptyList(), 0.2, null, extraBody, sessionId),
                listener);
        String summary = response == null ? "" : response.content().trim();
        if (summary.isEmpty()) {
            throw new IllegalStateException("model returned an empty summary");
        }

        List<Message> remaining = new ArrayList<>();
        if (tail.isEmpty() || tail.get(0).role() != Role.USER) {
            remaining.add(Message.user(CONTINUE_PROMPT));
        }
        remaining.addAll(trimToolResults(tail));
        return new Result(summary, remaining);
    }

    /**
     * Index of the first message kept verbatim. Prefers starting at a user message; never starts
     * at a tool result (it must follow its assistant tool call).
     */
    static int chooseSplit(List<Message> messages, long keepBudget) {
        long tail = 0;
        int bestUser = -1;
        int bestAny = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            tail += TokenEstimator.message(messages.get(i));
            if (tail > keepBudget && (bestUser >= 0 || bestAny >= 0)) {
                break;
            }
            Role role = messages.get(i).role();
            if (role == Role.USER) {
                bestUser = i;
            }
            if (role != Role.TOOL) {
                bestAny = i;
            }
        }
        int split = bestUser > 0 ? bestUser : bestAny;
        if (split <= 0) {
            // Everything fits (manual compaction): keep the newest user turn. Otherwise keep only
            // the last assistant step so at least the older part gets summarized.
            for (int i = messages.size() - 1; i > 0; i--) {
                if (messages.get(i).role() == Role.USER) {
                    return i;
                }
            }
            for (int i = messages.size() - 1; i > 0; i--) {
                if (messages.get(i).role() != Role.TOOL) {
                    return i;
                }
            }
            return 0;
        }
        return split;
    }

    static List<Message> trimToolResults(List<Message> messages) {
        List<Message> out = new ArrayList<>(messages.size());
        boolean changed = false;
        for (Message m : messages) {
            if (m.role() == Role.TOOL && m.content().length() > MAX_TOOL_RESULT_CHARS) {
                out.add(Message.toolResult(m.toolCallId(), headTail(m.content(), MAX_TOOL_RESULT_CHARS)));
                changed = true;
            } else {
                out.add(m);
            }
        }
        return changed ? out : messages;
    }

    private static String transcript(List<Message> messages, long maxChars) {
        StringBuilder sb = new StringBuilder();
        for (Message m : messages) {
            switch (m.role()) {
                case SYSTEM:
                    continue;
                case USER:
                    sb.append("\n[user]\n").append(m.content()).append('\n');
                    break;
                case ASSISTANT:
                    sb.append("\n[assistant]\n");
                    if (!m.content().isEmpty()) {
                        sb.append(m.content()).append('\n');
                    }
                    for (ToolCall call : m.toolCalls()) {
                        sb.append("-> ").append(call.name()).append(' ')
                                .append(headTail(call.arguments(), TRANSCRIPT_ARGS_CHARS)).append('\n');
                    }
                    break;
                case TOOL:
                    sb.append("\n[tool result]\n")
                            .append(headTail(m.content(), TRANSCRIPT_TOOL_RESULT_CHARS)).append('\n');
                    break;
                default:
                    break;
            }
        }
        if (sb.length() > maxChars) {
            // Keep the most recent part; the previous summary covers what came before.
            return "[...earlier part omitted...]\n" + sb.substring(sb.length() - (int) maxChars);
        }
        return sb.toString();
    }

    static String headTail(String s, int max) {
        if (s == null || s.length() <= max) {
            return s == null ? "" : s;
        }
        int half = max / 2;
        return s.substring(0, half) + "\n[... " + (s.length() - max) + " chars trimmed ...]\n"
                + s.substring(s.length() - half);
    }
}
