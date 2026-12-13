package com.termux.agent.core.tool;

import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class ToolContext {

    private final String workingDir;
    private final List<String> extraDirs;
    private final CommandRunner commandRunner;
    private final CommandOutputListener outputListener;
    private final BooleanSupplier abort;
    private boolean vision;
    private Consumer<String> imageSink;
    private java.util.function.Function<java.io.File, String> imageLoader;
    private PdfPages pdfPages;
    private com.termux.agent.core.SubAgents subAgents;
    private String agentId;
    private SecretStore secrets;
    private String callId;
    private static final long MAX_RAW_IMAGE = 8L * 1024 * 1024;

    public ToolContext(String workingDir, CommandRunner commandRunner) {
        this(workingDir, commandRunner, null, null);
    }

    public ToolContext(String workingDir, CommandRunner commandRunner, CommandOutputListener outputListener) {
        this(workingDir, commandRunner, outputListener, null);
    }

    public ToolContext(String workingDir, CommandRunner commandRunner, CommandOutputListener outputListener, BooleanSupplier abort) {
        this(workingDir, null, commandRunner, outputListener, abort);
    }

    public ToolContext(String workingDir, List<String> extraDirs, CommandRunner commandRunner,
                       CommandOutputListener outputListener, BooleanSupplier abort) {
        this.workingDir = workingDir == null || workingDir.isEmpty() ? "." : workingDir;
        this.extraDirs = extraDirs == null ? Collections.<String>emptyList() : extraDirs;
        this.commandRunner = commandRunner;
        this.outputListener = outputListener;
        this.abort = abort;
    }

    public String workingDir() {
        return workingDir;
    }

    /** Other directories the file tools may use, by absolute path. */
    public List<String> extraDirs() {
        return extraDirs;
    }

    public CommandRunner commandRunner() {
        return commandRunner;
    }

    public CommandOutputListener outputListener() {
        return outputListener;
    }

    public BooleanSupplier abort() {
        return abort;
    }

    /** Lets tools hand images (data: URLs) to the model; returns this context. */
    public ToolContext withImages(boolean vision, Consumer<String> sink) {
        this.vision = vision;
        this.imageSink = sink;
        return this;
    }

    /** Lets read show a PDF's pages to the model as images. */
    public ToolContext withPdfPages(PdfPages pages) {
        this.pdfPages = pages;
        return this;
    }

    /** Lets the agent tools start and manage the running agent's sub-agents. */
    public ToolContext withSubAgents(com.termux.agent.core.SubAgents subAgents) {
        this.subAgents = subAgents;
        return this;
    }

    /** Null when sub-agents can't be started (inside a sub-agent, or in tests). */
    public com.termux.agent.core.SubAgents subAgents() {
        return subAgents;
    }

    /** The user's saved secrets, for the secrets tool. */
    public ToolContext withSecrets(SecretStore secrets) {
        this.secrets = secrets;
        return this;
    }

    /** Null when no secrets are kept here. */
    public SecretStore secrets() {
        return secrets;
    }

    /** The id of the tool call being executed. */
    public ToolContext withCallId(String id) {
        this.callId = id;
        return this;
    }

    /** Null in tests that run a tool directly. */
    public String callId() {
        return callId;
    }

    /** Which agent runs the tool: null for the main agent, an id for a sub-agent. */
    public ToolContext withAgentId(String id) {
        this.agentId = id;
        return this;
    }

    /** Null for the main agent; tools with state (the browser) keep one per sub-agent. */
    public String agentId() {
        return agentId;
    }

    /** Null when PDF pages can't be drawn here. */
    public PdfPages pdfPages() {
        return pdfPages;
    }

    /** Turns an image file into a data: URL sized for the model; null to send the file as is. */
    public ToolContext withImageLoader(java.util.function.Function<java.io.File, String> loader) {
        this.imageLoader = loader;
        return this;
    }

    /** The image as a data: URL (via the app's loader when there is one: it downsizes photos). */
    public String loadImage(java.io.File file) throws java.io.IOException {
        if (imageLoader != null) {
            String url = imageLoader.apply(file);
            if (url == null) throw new java.io.IOException("not a readable image");
            return url;
        }
        if (file.length() > MAX_RAW_IMAGE) throw new java.io.IOException("image too large (" + file.length() / 1024 + " KB)");
        String name = file.getName().toLowerCase(java.util.Locale.ROOT);
        String mime = name.endsWith(".png") ? "image/png" : name.endsWith(".gif") ? "image/gif"
                : name.endsWith(".webp") ? "image/webp" : name.endsWith(".bmp") ? "image/bmp" : "image/jpeg";
        return "data:" + mime + ";base64," + java.util.Base64.getEncoder().encodeToString(java.nio.file.Files.readAllBytes(file.toPath()));
    }

    /** Whether the model can see images; without it, {@link #attachImage} is a no-op. */
    public boolean vision() {
        return vision && imageSink != null;
    }

    /** Shows the model an image (a data: URL) after this step's tool results. */
    public void attachImage(String dataUrl) {
        if (vision() && dataUrl != null && !dataUrl.isEmpty()) {
            imageSink.accept(dataUrl);
        }
    }
}
