package com.termux.agent.core;

public interface AgentListener {

    default void onUserMessage(String prompt) {
    }

    default void onStep(int step) {
    }

    default void onAssistantTextDelta(String delta) {
    }

    default void onReasoningDelta(String delta) {
    }

    default void onToolCallStart(String id, String name) {
    }

    default void onToolCallArgsDelta(String id, String argsDelta) {
    }

    default void onToolCallArgsComplete(String id, String toolName, String args) {
    }

    default void onToolResult(String toolCallId, String toolName, String result) {
    }

    /** A tool showed the model an image (a data: URL), such as a screenshot or an image file. */
    default void onToolImage(String toolCallId, String toolName, String dataUrl) {
    }

    default void onCommandOutput(String toolCallId, String toolName, String delta) {
    }

    default void onCommandErrorOutput(String toolCallId, String toolName, String delta) {
    }

    default void onComplete(String finalContent) {
    }

    /**
     * A request failed with a transient error and will be retried after {@code delayMs}.
     * Text streamed by the failed attempt is discarded; the retry streams it again.
     */
    default void onRetry(int attempt, int maxAttempts, long delayMs, Throwable error) {
    }

    /** Generation speed of the response just received (tokens/s, as exact as the server allows). */
    default void onGenerationStats(double tokensPerSecond, long outputTokens) {
    }

    default void onError(Throwable error) {
    }

    /**
     * Estimated tokens the next/last request occupies. {@code contextWindow} is 0 when unknown.
     * {@code exact} is true when the number was reported by the server rather than estimated.
     */
    default void onContextUsage(long usedTokens, long contextWindow, boolean exact) {
    }

    default void onCompactionStart(long tokensBefore, boolean automatic) {
    }

    default void onCompactionComplete(long tokensBefore, long tokensAfter, String summary) {
    }

    default void onCompactionFailed(String message) {
    }
}
