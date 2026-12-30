package com.agentic.desktop;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * The PATH of the user's terminal. A program started from the applications menu does not get what
 * .bashrc and the like add, such as node from nvm, and commands would seem not to be installed.
 */
final class UserEnv {

    private static String path;

    private UserEnv() {
    }

    static synchronized String path() {
        if (path == null) {
            path = read();
        }
        return path;
    }

    private static String read() {
        String own = System.getenv().getOrDefault("PATH", "/usr/local/bin:/usr/bin:/bin");
        String shell = System.getenv().getOrDefault("SHELL", "/bin/bash");
        if (!shell.matches(".*/(bash|zsh)")) {
            return own;
        }
        try {
            String mark = "agentic-path:";
            Process p = new ProcessBuilder(shell, "-ilc", "printf '\\n" + mark + "%s\\n' \"$PATH\"")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            Thread limit = new Thread(() -> {
                try {
                    if (!p.waitFor(5, TimeUnit.SECONDS)) {
                        p.descendants().forEach(ProcessHandle::destroyForcibly);
                        p.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {
                    // Only a time limit.
                }
            }, "path-limit");
            limit.setDaemon(true);
            limit.start();
            String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int at = text.lastIndexOf(mark);
            String found = at < 0 ? "" : text.substring(at + mark.length()).lines().findFirst().orElse("").trim();
            return found.isEmpty() ? own : found;
        } catch (java.io.IOException e) {
            return own;
        }
    }
}
