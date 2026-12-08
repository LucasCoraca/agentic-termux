package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.FakeCommandRunner;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class TermuxApiToolTest {

    @Test
    public void runsTermuxCommandWithQuotedArgs() throws Exception {
        FakeCommandRunner runner = new FakeCommandRunner().defaultResult(new CommandResult(0, "ok", "", false));
        TermuxApiTool tool = new TermuxApiTool();
        JsonObject args = new JsonObject();
        args.addProperty("command", "termux-notification");
        JsonArray commandArgs = new JsonArray();
        commandArgs.add("-t");
        commandArgs.add("It's");
        commandArgs.add("-m");
        commandArgs.add("hello");
        args.add("args", commandArgs);
        String result = tool.execute(args, new ToolContext(".", runner));
        assertEquals("termux-notification '-t' 'It'\\''s' '-m' 'hello'", runner.commands().get(0));
        assertTrue(result.contains("exit_code: 0"));
        assertTrue(result.contains("ok"));
    }

    @Test
    public void rejectsNonTermuxCommand() {
        TermuxApiTool tool = new TermuxApiTool();
        FakeCommandRunner runner = new FakeCommandRunner();
        JsonObject args = new JsonObject();
        args.addProperty("command", "rm");
        assertThrows(IllegalArgumentException.class, () -> tool.execute(args, new ToolContext(".", runner)));
        assertTrue(runner.commands().isEmpty());
    }

    @Test
    public void missingCommandIsRejected() {
        TermuxApiTool tool = new TermuxApiTool();
        FakeCommandRunner runner = new FakeCommandRunner();
        assertThrows(IllegalArgumentException.class, () -> tool.execute(new JsonObject(), new ToolContext(".", runner)));
        assertTrue(runner.commands().isEmpty());
    }
}
