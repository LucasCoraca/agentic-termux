package com.termux.agent.core.llm;

/** A failed LLM request; says whether trying again later may succeed. */
public class LlmException extends RuntimeException {

    /** HTTP status, or -1 when the request failed before/without a response (network, stream). */
    private final int status;
    /** Server-requested wait (Retry-After), in milliseconds; 0 when not given. */
    private final long retryAfterMs;

    public LlmException(String message, int status, long retryAfterMs, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.retryAfterMs = Math.max(0, retryAfterMs);
    }

    public int status() {
        return status;
    }

    public long retryAfterMs() {
        return retryAfterMs;
    }

    /**
     * Connection problems, timeouts, rate limits and server-side errors are transient; bad
     * requests, auth errors and unknown models are not.
     */
    public boolean isRetryable() {
        if (status < 0) {
            return true;
        }
        return status == 408 || status == 409 || status == 425 || status == 429 || status >= 500;
    }

    /** Parses a Retry-After header (seconds or HTTP date); 0 when absent or unreadable. */
    public static long parseRetryAfter(String header) {
        if (header == null || header.trim().isEmpty()) {
            return 0;
        }
        String h = header.trim();
        try {
            return (long) (Double.parseDouble(h) * 1000);
        } catch (NumberFormatException ignored) {
        }
        try {
            long at = java.time.ZonedDateTime.parse(h, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli();
            return Math.max(0, at - System.currentTimeMillis());
        } catch (RuntimeException ignored) {
            return 0;
        }
    }
}
