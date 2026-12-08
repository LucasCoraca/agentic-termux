package com.termux.agent.core;

import com.termux.agent.core.tool.CommandResult;
import com.termux.agent.core.tool.CommandRunner;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

public final class FakeCommandRunner implements CommandRunner {

    private final List<String> commands = new ArrayList<>();
    private final Deque<CommandResult> results = new ArrayDeque<>();
    private CommandResult defaultResult = new CommandResult(0, "", "", false);

    public FakeCommandRunner enqueue(CommandResult result) {
        results.add(result);
        return this;
    }

    public FakeCommandRunner defaultResult(CommandResult result) {
        this.defaultResult = result;
        return this;
    }

    public List<String> commands() {
        return commands;
    }

    @Override
    public CommandResult run(String command, String workingDir, int timeoutMillis) {
        commands.add(command);
        CommandResult result = results.poll();
        return result == null ? defaultResult : result;
    }
}
