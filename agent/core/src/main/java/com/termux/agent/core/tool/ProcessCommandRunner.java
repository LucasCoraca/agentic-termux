package com.termux.agent.core.tool;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public final class ProcessCommandRunner implements CommandRunner {

    private final String shellPath;
    private final Map<String, String> extraEnv;

    public ProcessCommandRunner() {
        this("/bin/sh", Collections.emptyMap());
    }

    public ProcessCommandRunner(String shellPath, Map<String, String> extraEnv) {
        this.shellPath = shellPath;
        this.extraEnv = extraEnv == null ? Collections.emptyMap() : extraEnv;
    }

    @Override
    public CommandResult run(String command, String workingDir, int timeoutMillis) throws Exception {
        return run(command, workingDir, timeoutMillis, new CommandOutputListener() {
        });
    }

    @Override
    public CommandResult run(String command, String workingDir, int timeoutMillis, CommandOutputListener listener, BooleanSupplier abort) throws Exception {
        CommandOutputListener safeListener = listener == null ? new CommandOutputListener() {
        } : listener;
        ProcessBuilder pb = new ProcessBuilder(shellPath, "-c", command);
        pb.environment().putAll(extraEnv);
        if (workingDir != null && !workingDir.isEmpty()) {
            File dir = new File(workingDir);
            if (dir.exists()) {
                pb.directory(dir);
            }
        }
        Process process = pb.start();
        process.getOutputStream().close();
        StreamGobbler out = new StreamGobbler(process.getInputStream(), safeListener, false);
        StreamGobbler err = new StreamGobbler(process.getErrorStream(), safeListener, true);
        out.start();
        err.start();
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMillis);
        boolean finished = false;
        boolean aborted = false;
        while (true) {
            if (abort != null && abort.getAsBoolean()) {
                aborted = true;
                break;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                finished = false;
                break;
            }
            finished = process.waitFor(Math.min(200, remaining), TimeUnit.MILLISECONDS);
            if (finished) {
                break;
            }
        }
        if (aborted) {
            process.destroyForcibly();
            process.waitFor(1, TimeUnit.SECONDS);
            out.join(1000);
            err.join(1000);
            return new CommandResult(-1, out.output(), err.output(), false, true);
        }
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(1, TimeUnit.SECONDS);
            out.join(1000);
            err.join(1000);
            return new CommandResult(-1, out.output(), err.output(), true);
        }
        out.join(5000);
        err.join(5000);
        int exitCode = process.exitValue();
        return new CommandResult(exitCode, out.output(), err.output(), false);
    }

    private static final class StreamGobbler extends Thread {

        private final InputStream input;
        private final CommandOutputListener listener;
        private final boolean errorStream;
        private final StringBuilder output = new StringBuilder();

        StreamGobbler(InputStream input, CommandOutputListener listener, boolean errorStream) {
            this.input = input;
            this.listener = listener;
            this.errorStream = errorStream;
            setDaemon(true);
        }

        @Override
        public void run() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                char[] buffer = new char[4096];
                int read;
                while ((read = reader.read(buffer)) != -1) {
                    String delta = new String(buffer, 0, read);
                    synchronized (output) {
                        output.append(buffer, 0, read);
                    }
                    if (errorStream) {
                        listener.onError(delta);
                    } else {
                        listener.onOutput(delta);
                    }
                }
            } catch (IOException ignored) {
            }
        }

        String output() {
            synchronized (output) {
                return output.toString();
            }
        }
    }
}
