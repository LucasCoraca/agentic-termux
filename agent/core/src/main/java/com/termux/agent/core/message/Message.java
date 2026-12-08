package com.termux.agent.core.message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class Message {

    private final Role role;
    private final String content;
    private final List<ToolCall> toolCalls;
    private final String toolCallId;
    /** Images attached to a user message, as data: or https: URLs (OpenAI image_url). */
    private final List<String> images;

    private Message(Role role, String content, List<ToolCall> toolCalls, String toolCallId) {
        this(role, content, toolCalls, toolCallId, null);
    }

    private Message(Role role, String content, List<ToolCall> toolCalls, String toolCallId, List<String> images) {
        this.role = role;
        this.content = content == null ? "" : content;
        this.toolCalls = toolCalls == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(toolCalls));
        this.toolCallId = toolCallId;
        this.images = images == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(images));
    }

    public static Message system(String content) {
        return new Message(Role.SYSTEM, content, null, null);
    }

    public static Message user(String content) {
        return new Message(Role.USER, content, null, null);
    }

    /** A user message with images (data: or https: URLs) for models with vision. */
    public static Message user(String content, List<String> images) {
        return new Message(Role.USER, content, null, null, images);
    }

    public static Message assistant(String content, List<ToolCall> toolCalls) {
        return new Message(Role.ASSISTANT, content, toolCalls, null);
    }

    public static Message toolResult(String toolCallId, String content) {
        return new Message(Role.TOOL, content, null, toolCallId);
    }

    public Role role() {
        return role;
    }

    public String content() {
        return content;
    }

    public List<ToolCall> toolCalls() {
        return toolCalls;
    }

    public String toolCallId() {
        return toolCallId;
    }

    public List<String> images() {
        return images;
    }

    public boolean hasImages() {
        return !images.isEmpty();
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
