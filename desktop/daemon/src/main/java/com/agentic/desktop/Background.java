package com.agentic.desktop;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Lets protected commands leave something running, such as a web server to look at in the browser.
 *
 * <p>A process namespace dies with its first process, so one that only waits is kept per
 * conversation, and every command joins it. The view of the files is still made anew for each
 * command. Later commands see the processes earlier ones left, and can stop them.
 *
 * <p>They end with the conversation or the background process, and {@link #KEEP_MS} after the
 * conversation's last command or run, so nothing forgotten runs forever.
 */
final class Background implements Feature {

    private static final long KEEP_MS = Long.getLong("agentic.backgroundSeconds", TimeUnit.HOURS.toSeconds(2)) * 1000;

    private static final class Keeper {
        final Process process;
        final long inner;
        volatile long usedAt = System.currentTimeMillis();

        Keeper(Process process, long inner) {
            this.process = process;
            this.inner = inner;
        }

        /** Whether commands left something running. They become children of the first process. */
        boolean inUse() {
            return ProcessHandle.of(inner).map(p -> p.children().findAny().isPresent()).orElse(false);
        }

        void end() {
            process.destroyForcibly();
            ProcessHandle.of(inner).ifPresent(ProcessHandle::destroyForcibly); // And with it, all in there.
        }
    }

    private final Host host;
    private final Map<String, Keeper> keepers = new HashMap<>();
    private Boolean works;

    Background(Host host) {
        this.host = host;
        host.sandbox().background = this;
        host.timer().scheduleWithFixedDelay(this::tidy, 5, 5, TimeUnit.SECONDS);
    }

    /**
     * The command line that runs a sandboxed command among the conversation's processes.
     *
     * @param tmp the conversation's own folder, named after it
     */
    synchronized List<String> join(List<String> sandboxed, Path tmp) {
        if (!works()) {
            return sandboxed;
        }
        try {
            String id = tmp.getFileName().toString();
            Keeper keeper = keepers.get(id);
            if (keeper == null || !keeper.process.isAlive()) {
                keeper = start();
                keepers.put(id, keeper);
            }
            keeper.usedAt = System.currentTimeMillis();
            return join(sandboxed, keeper);
        } catch (IOException e) {
            System.err.println("background: " + e.getMessage());
            return sandboxed;
        }
    }

    private static List<String> join(List<String> sandboxed, Keeper keeper) {
        List<String> argv = new ArrayList<>(List.of("/bin/bash", "-c",
                "exec 8</proc/" + keeper.inner + "/ns/user 9</proc/" + keeper.inner + "/ns/pid && exec \"$@\"", "sh"));
        for (String word : sandboxed) {
            if (word.equals("--unshare-pid")) {
                argv.addAll(List.of("--userns", "8", "--pidns", "9"));
            } else {
                argv.add(word);
            }
        }
        return argv;
    }

    /** Its first process ends when our end of its input closes, however we end. It sees no files but programs. */
    private static Keeper start() throws IOException {
        Process process = new ProcessBuilder("bwrap", "--unshare-user", "--unshare-pid", "--unshare-ipc", "--as-pid-1", "--new-session",
                "--clearenv", "--ro-bind", "/usr", "/usr", "--ro-bind-try", "/bin", "/bin", "--ro-bind-try", "/lib", "/lib",
                "--ro-bind-try", "/lib64", "/lib64", "--proc", "/proc",
                // Bash also collects what ended, which not every program does as the first process.
                "/bin/bash", "-c", "echo ready; read -r _").redirectErrorStream(true).start();
        BufferedReader said = process.inputReader();
        String line = said.readLine();
        long inner = process.children().mapToLong(ProcessHandle::pid).findFirst().orElse(0);
        if (!"ready".equals(line) || inner == 0) {
            process.destroyForcibly();
            throw new IOException(String.valueOf(line));
        }
        return new Keeper(process, inner);
    }

    /** Some systems do not let one join a namespace; commands then take what they started with them. */
    private synchronized boolean works() {
        if (works == null) {
            works = false;
            if (host.sandbox().problem() == null) {
                try {
                    Keeper keeper = start();
                    Process p = new ProcessBuilder(join(List.of("bwrap", "--unshare-pid", "--ro-bind", "/", "/", "--dev", "/dev",
                            "--proc", "/proc", "true"), keeper)).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                    works = p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
                    p.destroyForcibly();
                    keeper.end();
                } catch (IOException e) {
                    System.err.println("background: " + e.getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return works;
    }

    @Override
    public String prompt(Run run) {
        if (!host.settings().data().sandbox) {
            return "";
        }
        return works()
                ? "## Background processes\nA server or watcher started with `&` keeps running after its command ends, and later "
                + "commands can reach and stop it. Send its output to a file. It ends when this conversation is deleted, "
                + "or after " + TimeUnit.MILLISECONDS.toHours(KEEP_MS) + " hours without a message here."
                : "## Background processes\nProcesses left running after a command ends are stopped.";
    }

    private synchronized void tidy() {
        long before = System.currentTimeMillis() - KEEP_MS;
        keepers.entrySet().removeIf(e -> {
            Keeper keeper = e.getValue();
            if (host.agent().run(e.getKey()) != null) {
                keeper.usedAt = System.currentTimeMillis();
                return false;
            }
            if (keeper.usedAt < before || !keeper.inUse()) {
                keeper.end();
                return true;
            }
            return false;
        });
    }

    @Override
    public synchronized boolean busy() {
        return keepers.values().stream().anyMatch(Keeper::inUse);
    }

    @Override
    public synchronized void removed(String conversationId) {
        Keeper keeper = keepers.remove(conversationId);
        if (keeper != null) {
            keeper.end();
        }
    }

    @Override
    public synchronized void close() {
        keepers.values().forEach(Keeper::end);
        keepers.clear();
    }
}
