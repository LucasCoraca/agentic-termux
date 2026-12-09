package com.termux.agent.core.tool;

import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

public final class ToolContext {

    private final String workingDir;
    private final List<String> extraDirs;
    private final CommandRunner commandRunner;
    private final CommandOutputListener outputListener;
    private final BooleanSupplier abort;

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
}
