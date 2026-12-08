package com.termux.agent.core.session;

import com.termux.agent.core.message.Message;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class Session {

    private final String id;
    private final List<Message> messages = new ArrayList<>();
    private String summary = "";
    /** Prompt tokens the server reported for the last request, or -1 when unknown. */
    private long lastPromptTokens = -1;
    /** Number of session messages that were part of that last request. */
    private int lastPromptMessageCount;

    public Session() {
        this(UUID.randomUUID().toString());
    }

    public Session(String id) {
        this.id = id == null || id.isEmpty() ? UUID.randomUUID().toString() : id;
    }

    /** Stable identifier for this conversation, sent to providers that route by session. */
    public String id() {
        return id;
    }

    public synchronized void add(Message message) {
        messages.add(message);
    }

    public synchronized List<Message> messages() {
        return Collections.unmodifiableList(new ArrayList<>(messages));
    }

    public synchronized int size() {
        return messages.size();
    }

    /** Summary of older messages that were compacted away; empty when nothing was compacted. */
    public synchronized String summary() {
        return summary;
    }

    /** Replaces the history with {@code remaining} and records the summary of what was dropped. */
    public synchronized void compact(String newSummary, List<Message> remaining) {
        summary = newSummary == null ? "" : newSummary;
        messages.clear();
        messages.addAll(remaining);
        lastPromptTokens = -1;
        lastPromptMessageCount = 0;
    }

    public synchronized void recordPromptTokens(long promptTokens, int messageCount) {
        lastPromptTokens = promptTokens;
        lastPromptMessageCount = messageCount;
    }

    public synchronized long lastPromptTokens() {
        return lastPromptTokens;
    }

    public synchronized int lastPromptMessageCount() {
        return lastPromptMessageCount;
    }

    public synchronized void clear() {
        messages.clear();
        summary = "";
        lastPromptTokens = -1;
        lastPromptMessageCount = 0;
    }
}
