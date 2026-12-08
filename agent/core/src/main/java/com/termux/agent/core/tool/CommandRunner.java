package com.termux.agent.core.tool;

import java.util.function.BooleanSupplier;

public interface CommandRunner {

    CommandResult run(String command, String workingDir, int timeoutMillis) throws Exception;

    default CommandResult run(String command, String workingDir, int timeoutMillis, CommandOutputListener listener) throws Exception {
        return run(command, workingDir, timeoutMillis, listener, null);
    }

    default CommandResult run(String command, String workingDir, int timeoutMillis, CommandOutputListener listener, BooleanSupplier abort) throws Exception {
        return run(command, workingDir, timeoutMillis);
    }
}
