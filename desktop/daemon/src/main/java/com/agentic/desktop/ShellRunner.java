package com.agentic.desktop;

import com.termux.agent.core.tool.CommandOutputListener;
import com.termux.agent.core.tool.CommandResult;
import com.termux.agent.core.tool.CommandRunner;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Runs the agent's shell commands, inside the {@link Sandbox} when there is one. */
final class ShellRunner implements CommandRunner {

    /** Output kept from each end of a stream; the middle of anything longer is left out. */
    static final int KEEP = 50_000;

    private final Sandbox sandbox;
    private final Path tmp;
    private final Collection<Path> readable;
    /** Added to what commands inherit. */
    final java.util.Map<String, String> environment = new java.util.HashMap<>();

    /** @param sandbox null to run commands with everything the user can do */
    ShellRunner(Sandbox sandbox, Path tmp, Collection<Path> readable) {
        this.sandbox = sandbox;
        this.tmp = tmp;
        this.readable = readable;
    }

    @Override
    public CommandResult run(String command, String workingDir, int timeoutMillis) throws Exception {
        return run(command, workingDir, timeoutMillis, null, null);
    }

    @Override
    public CommandResult run(String command, String workingDir, int timeoutMillis, CommandOutputListener listener,
                             BooleanSupplier abort) throws Exception {
        if (timeoutMillis > 0 && timeoutMillis < 1000) {
            timeoutMillis *= 1000; // Models often mean seconds, and nothing useful is over in less than one.
        }
        Path dir = Path.of(workingDir);
        List<String> argv = new ArrayList<>();
        if (sandbox != null) {
            String problem = sandbox.problem();
            if (problem != null) {
                // Never quietly run unprotected what the user believes is protected.
                throw new IOException("the command was not run, because it could not be protected: " + problem
                        + ". The user can install it, or turn off \"Protect my files\" in Settings");
            }
            List<String> wrapped = sandbox.wrap(dir, tmp, readable);
            argv.addAll(sandbox.background == null ? wrapped : sandbox.background.join(wrapped, tmp));
        }
        java.util.Map<String, String> secrets = new java.util.HashMap<>();
        argv.addAll(List.of("/bin/bash", "-c", Secrets.takeOut(command, secrets)));
        ProcessBuilder builder = new ProcessBuilder(argv).directory(dir.toFile());
        builder.environment().put("TERM", "dumb");
        builder.environment().putAll(secrets);
        builder.environment().putAll(environment);
        Process process = builder.start();
        process.getOutputStream().close();
        CommandOutputListener out = listener == null ? new CommandOutputListener() {
        } : listener;
        Gobbler stdout = new Gobbler(process.getInputStream(), out::onOutput);
        Gobbler stderr = new Gobbler(process.getErrorStream(), out::onError);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
        boolean finished = false;
        boolean aborted = false;
        while (!finished && !aborted && System.nanoTime() < deadline) {
            finished = process.waitFor(100, TimeUnit.MILLISECONDS);
            aborted = !finished && abort != null && abort.getAsBoolean();
        }
        if (!finished) {
            // The children too: killing only the shell would leave a build or server going.
            List<ProcessHandle> children = process.descendants().toList();
            process.destroyForcibly();
            children.forEach(ProcessHandle::destroyForcibly);
            process.waitFor(1, TimeUnit.SECONDS);
        }
        // A server left in the background keeps the pipe open; do not wait for it.
        stdout.join(1000);
        stderr.join(1000);
        return new CommandResult(finished ? process.exitValue() : -1, stdout.text(), stderr.text(),
                !finished && !aborted, aborted);
    }

    private interface Sink {
        void accept(String text);
    }

    private static final class Gobbler extends Thread {
        private final InputStream input;
        private final Sink sink;
        private final StringBuilder head = new StringBuilder();
        private final StringBuilder tail = new StringBuilder();
        private long dropped;

        Gobbler(InputStream input, Sink sink) {
            super("shell-output");
            this.input = input;
            this.sink = sink;
            setDaemon(true);
            start();
        }

        @Override
        public void run() {
            try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
                char[] buffer = new char[8192];
                for (int n; (n = reader.read(buffer)) != -1; ) {
                    String text = new String(buffer, 0, n);
                    keep(text);
                    sink.accept(text);
                }
            } catch (IOException ignored) {
                // The process was killed.
            }
        }

        private synchronized void keep(String text) {
            int room = Math.min(text.length(), KEEP - head.length());
            head.append(text, 0, room);
            tail.append(text, room, text.length());
            if (tail.length() > 2 * KEEP) {
                int cut = tail.length() - KEEP;
                tail.delete(0, cut);
                dropped += cut;
            }
        }

        synchronized String text() {
            int cut = Math.max(0, tail.length() - KEEP);
            long left = dropped + cut;
            return head + (left == 0 ? "" : "\n… (" + left + " characters left out) …\n") + tail.substring(cut);
        }
    }
}
