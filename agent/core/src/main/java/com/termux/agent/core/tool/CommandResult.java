package com.termux.agent.core.tool;

public final class CommandResult {

    private final int exitCode;
    private final String stdout;
    private final String stderr;
    private final boolean timedOut;
    private final boolean aborted;

    public CommandResult(int exitCode, String stdout, String stderr, boolean timedOut) {
        this(exitCode, stdout, stderr, timedOut, false);
    }

    public CommandResult(int exitCode, String stdout, String stderr, boolean timedOut, boolean aborted) {
        this.exitCode = exitCode;
        this.stdout = stdout == null ? "" : stdout;
        this.stderr = stderr == null ? "" : stderr;
        this.timedOut = timedOut;
        this.aborted = aborted;
    }

    public int exitCode() {
        return exitCode;
    }

    public String stdout() {
        return stdout;
    }

    public String stderr() {
        return stderr;
    }

    public boolean timedOut() {
        return timedOut;
    }

    public boolean aborted() {
        return aborted;
    }

    public boolean success() {
        return !timedOut && !aborted && exitCode == 0;
    }

    public String combinedOutput() {
        StringBuilder sb = new StringBuilder();
        if (!stdout.isEmpty()) {
            sb.append(stdout);
        }
        if (!stderr.isEmpty()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(stderr);
        }
        return sb.toString();
    }
}
