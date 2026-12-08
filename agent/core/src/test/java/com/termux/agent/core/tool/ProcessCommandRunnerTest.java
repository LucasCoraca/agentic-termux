package com.termux.agent.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ProcessCommandRunnerTest {

    @Test
    void runsEcho() throws Exception {
        CommandResult result = new ProcessCommandRunner().run("echo hello", ".", 5000);
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("hello"));
    }

    @Test
    void capturesExitCode() throws Exception {
        CommandResult result = new ProcessCommandRunner().run("exit 3", ".", 5000);
        assertEquals(3, result.exitCode());
    }

    @Test
    void timesOut() throws Exception {
        CommandResult result = new ProcessCommandRunner().run("sleep 1", ".", 100);
        assertTrue(result.timedOut());
    }

    @Test
    void abortsRunningCommand() throws Exception {
        AtomicBoolean abort = new AtomicBoolean(false);
        AtomicReference<CommandResult> resultRef = new AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                resultRef.set(new ProcessCommandRunner().run("sleep 30", ".", 60000, null, abort::get));
            } catch (Exception ignored) {
            }
        });
        runner.start();
        Thread.sleep(700);
        long start = System.currentTimeMillis();
        abort.set(true);
        runner.join(5000);
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(!runner.isAlive(), "runner should stop after abort");
        assertTrue(elapsed < 4000, "abort should return quickly, took " + elapsed + "ms");
        CommandResult result = resultRef.get();
        assertTrue(result != null && result.aborted(), "result should be marked aborted");
    }

    @Test
    void streamsCommandOutput() throws Exception {
        List<String> chunks = Collections.synchronizedList(new ArrayList<>());
        CommandResult result = new ProcessCommandRunner().run("echo hello", ".", 5000, new CommandOutputListener() {
            @Override
            public void onOutput(String delta) {
                chunks.add(delta);
            }
        });
        assertEquals(0, result.exitCode());
        assertTrue(String.join("", chunks).contains("hello"));
    }
}
