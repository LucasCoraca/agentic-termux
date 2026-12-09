package com.termux.agent.core.config;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class AgentConfig {

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final String systemPrompt;
    private final int maxSteps;
    private final double temperature;
    private final String workingDir;
    private final List<String> extraDirs;
    private final int maxRepeatedToolCalls;
    private final int maxRetries;
    private final long retryBaseDelayMs;
    private final JsonObject extraBody;
    private final int contextWindow;
    private final boolean vision;
    private final double compactThreshold;

    private AgentConfig(Builder b) {
        this.baseUrl = b.baseUrl;
        this.apiKey = b.apiKey;
        this.model = b.model;
        this.systemPrompt = b.systemPrompt;
        this.maxSteps = b.maxSteps;
        this.temperature = b.temperature;
        this.workingDir = b.workingDir;
        this.extraDirs = Collections.unmodifiableList(new ArrayList<>(b.extraDirs));
        this.maxRepeatedToolCalls = b.maxRepeatedToolCalls;
        this.maxRetries = b.maxRetries;
        this.retryBaseDelayMs = b.retryBaseDelayMs;
        this.extraBody = b.extraBody;
        this.contextWindow = b.contextWindow;
        this.vision = b.vision;
        this.compactThreshold = b.compactThreshold;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String apiKey() {
        return apiKey;
    }

    public String model() {
        return model;
    }

    public String systemPrompt() {
        return systemPrompt;
    }

    public int maxSteps() {
        return maxSteps;
    }

    public double temperature() {
        return temperature;
    }

    public String workingDir() {
        return workingDir;
    }

    /** Directories besides the working directory that the file tools may use by absolute path. */
    public List<String> extraDirs() {
        return extraDirs;
    }

    /** Retries of a request that failed with a transient error (0 = fail at once). */
    public int maxRetries() {
        return maxRetries;
    }

    /** First retry delay; doubles per attempt up to 15x. */
    public long retryBaseDelayMs() {
        return retryBaseDelayMs;
    }

    public int maxRepeatedToolCalls() {
        return maxRepeatedToolCalls;
    }

    public JsonObject extraBody() {
        return extraBody;
    }

    /** Model context window in tokens; 0 disables automatic compaction. */
    /** Whether the model accepts images; when false, attached images are described as text only. */
    public boolean vision() {
        return vision;
    }

    public int contextWindow() {
        return contextWindow;
    }

    /** Fraction of the context window at which the conversation is compacted automatically. */
    public double compactThreshold() {
        return compactThreshold;
    }

    /** A builder pre-filled with this config's values. */
    public Builder toBuilder() {
        return new Builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .model(model)
                .systemPrompt(systemPrompt)
                .maxSteps(maxSteps)
                .temperature(temperature)
                .workingDir(workingDir)
                .extraDirs(extraDirs)
                .maxRepeatedToolCalls(maxRepeatedToolCalls)
                .maxRetries(maxRetries)
                .retryBaseDelayMs(retryBaseDelayMs)
                .extraBody(extraBody)
                .contextWindow(contextWindow)
                .vision(vision)
                .compactThreshold(compactThreshold);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String baseUrl = "http://127.0.0.1:8080/v1";
        private String apiKey = "";
        private String model = "local-model";
        private String systemPrompt = "";
        private int maxSteps = 0;
        private double temperature = 0.2;
        private String workingDir = ".";
        private List<String> extraDirs = Collections.emptyList();
        private int maxRepeatedToolCalls = 3;
        private int maxRetries = 5;
        private long retryBaseDelayMs = 2_000L;
        private JsonObject extraBody = new JsonObject();
        private int contextWindow = 0;
        private boolean vision = false;
        private double compactThreshold = 0.8;

        public Builder baseUrl(String v) {
            this.baseUrl = v;
            return this;
        }

        public Builder apiKey(String v) {
            this.apiKey = v;
            return this;
        }

        public Builder model(String v) {
            this.model = v;
            return this;
        }

        public Builder systemPrompt(String v) {
            this.systemPrompt = v;
            return this;
        }

        public Builder maxSteps(int v) {
            this.maxSteps = v;
            return this;
        }

        public Builder temperature(double v) {
            this.temperature = v;
            return this;
        }

        public Builder workingDir(String v) {
            this.workingDir = v;
            return this;
        }

        public Builder extraDirs(List<String> v) {
            this.extraDirs = v == null ? Collections.<String>emptyList() : v;
            return this;
        }

        public Builder retryBaseDelayMs(long v) {
            this.retryBaseDelayMs = Math.max(0, v);
            return this;
        }

        public Builder maxRetries(int v) {
            this.maxRetries = Math.max(0, v);
            return this;
        }

        public Builder maxRepeatedToolCalls(int v) {
            this.maxRepeatedToolCalls = v;
            return this;
        }

        public Builder extraBody(JsonObject v) {
            this.extraBody = v == null ? new JsonObject() : v;
            return this;
        }

        public Builder vision(boolean v) {
            this.vision = v;
            return this;
        }

        public Builder contextWindow(int v) {
            this.contextWindow = Math.max(0, v);
            return this;
        }

        public Builder compactThreshold(double v) {
            this.compactThreshold = v;
            return this;
        }

        public AgentConfig build() {
            return new AgentConfig(this);
        }
    }
}
