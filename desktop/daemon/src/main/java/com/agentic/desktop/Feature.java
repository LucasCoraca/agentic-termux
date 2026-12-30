package com.agentic.desktop;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.ToolRegistry;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

/** A part of the agent that can stand on its own: the browser, routines, secrets… */
interface Feature {

    /** What a feature gets from the background process. */
    interface Host {
        Dirs dirs();

        Settings settings();

        Store store();

        Sandbox sandbox();

        Agent agent();

        Notifier notifier();

        ExecutorService threads();

        ScheduledExecutorService timer();

        /** Answers requests of windows with this name. Called on a thread of its own, so it may block. */
        void method(String name, Method method);

        /** Sends {@code {event, ...}} to every window. */
        void broadcast(String event, JsonObject data);

        /** Sends the settings to every window again, after {@link Feature#view} would answer differently. */
        void settingsChanged();

        /** Whether the user is looking at it. */
        boolean isWatched(Conversation c);

        void deleteConversation(String id) throws java.io.IOException;
    }

    interface Method {
        JsonElement call(JsonObject params) throws Exception;
    }

    /** Adds its tools for a run. */
    default void tools(ToolRegistry registry, Run run) {
    }

    /** Folders to look for skills in. */
    default java.util.List<java.io.File> skillRoots() {
        return java.util.List.of();
    }

    /** Set for the agent's shell commands. */
    default java.util.Map<String, String> shellEnv() {
        return java.util.Map.of();
    }

    /** Files the agent and its commands may read although they are in a hidden place. */
    default java.util.List<java.nio.file.Path> readable() {
        return java.util.List.of();
    }

    /** A section for the system prompt, or an empty string. */
    default String prompt(Run run) {
        return "";
    }

    /** Decides about a call before anything else does; null leaves it to the usual rules. */
    default com.termux.agent.core.permission.PermissionDecision decide(Run run, com.termux.agent.core.message.ToolCall call,
                                                                       JsonObject args) {
        return null;
    }

    /** The saved secrets for a run, or null when this feature has none. */
    default com.termux.agent.core.tool.SecretStore secrets(Run run) {
        return null;
    }

    /** True for tools that need no permission of their own. */
    default boolean harmless(String tool) {
        return false;
    }

    /** Adds what windows should know to the settings they get. */
    default void view(JsonObject settings) {
    }

    /** True keeps the background process alive with no window open and no run going on. */
    default boolean busy() {
        return false;
    }

    /** A sub-agent of a run began or ended its work. */
    default void subAgentStarted(Run run, String agentId, String title) {
    }

    default void subAgentEnded(Run run, String agentId) {
    }

    /** A run ended; its conversation stays. */
    default void ended(Run run) {
    }

    /** A conversation was deleted. */
    default void removed(String conversationId) {
    }

    default void close() {
    }
}
