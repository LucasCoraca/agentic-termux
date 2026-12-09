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
