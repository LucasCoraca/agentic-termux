package com.termux.agent.core.tool;

import java.util.function.BooleanSupplier;

public final class ToolContext {

    private final String workingDir;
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
        this.workingDir = workingDir == null || workingDir.isEmpty() ? "." : workingDir;
        this.commandRunner = commandRunner;
        this.outputListener = outputListener;
        this.abort = abort;
    }

    public String workingDir() {
        return workingDir;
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
