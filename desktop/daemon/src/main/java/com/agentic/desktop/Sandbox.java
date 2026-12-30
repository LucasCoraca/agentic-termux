package com.agentic.desktop;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * What a protected command may see and change, enforced with bubblewrap: the system read-only,
 * the working directory and a private /tmp writable, and the hidden files in the home directory
 * (keys, tokens, browser profiles) out of sight unless they are known to be harmless tools.
 *
 * <p>On Android the app's own sandbox did this; here the agent would otherwise run with
 * everything the user can do.
 */
final class Sandbox {

    /** Hidden entries of the home directory commands may read, because tools live there. */
    private static final Set<String> TOOLS = Set.of(
            ".bashrc", ".profile", ".gitconfig", ".nvm", ".rustup", ".cargo", ".pyenv", ".rbenv", ".sdkman", ".bun",
            ".deno", ".dotnet", ".volta", ".asdf", ".gradle", ".m2");
    /** The same below .config and .local, which mix tools with secrets. */
    private static final List<String> NESTED_TOOLS = List.of(
            ".config/git", ".local/bin", ".local/lib", ".local/share/uv", ".local/share/mise", ".local/share/fnm",
            ".local/share/pnpm");
    /** Files inside the above that hold credentials. */
    private static final List<String> CREDENTIALS = List.of(
            ".cargo/credentials", ".cargo/credentials.toml", ".gradle/gradle.properties", ".m2/settings.xml",
            ".m2/settings-security.xml");
    /** Not hidden by name, but holds browser profiles. */
    private static final String SNAP = "snap";

    private final Dirs dirs;
    private final Path home;
    private volatile String problem;
    /** Keeps what commands leave running; null when they take it with them. */
    volatile Background background;

    Sandbox(Dirs dirs) throws IOException {
        this.dirs = dirs;
        this.home = dirs.home.toRealPath();
    }

    /** Why commands cannot be protected on this computer, or null if they can. */
    synchronized String problem() {
        if (problem == null) {
            problem = check();
        }
        return problem.isEmpty() ? null : problem;
    }

    private static String check() {
        try {
            Process p = new ProcessBuilder("bwrap", "--unshare-pid", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc", "true")
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "bubblewrap does not respond";
            }
            String output = new String(p.getInputStream().readAllBytes()).trim();
            return p.exitValue() == 0 ? "" : "bubblewrap does not work here: " + output;
        } catch (IOException e) {
            return "bubblewrap is not installed (package: bubblewrap)";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    /**
     * The bubblewrap command line in front of the command.
     *
     * @param tmp what the command sees as /tmp; kept between commands of a conversation
     * @param readable files and folders to show even if they are in a hidden place
     */
    List<String> wrap(Path workDir, Path tmp, Collection<Path> readable) throws IOException {
        Path work = workDir.toRealPath();
        Files.createDirectories(tmp);
        Path cache = dirs.cache.resolve("home-cache");
        Files.createDirectories(cache);

        // No access to other processes, whose /proc entries lead back to the real files.
        List<String> a = new ArrayList<>(List.of("bwrap", "--die-with-parent", "--new-session",
                "--unshare-pid", "--unshare-ipc", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                // Session bus, keyring agent, container and our own sockets are here: each is a way out.
                "--tmpfs", "/run"));
        for (String dir : List.of("/run/systemd/resolve", "/run/NetworkManager", "/run/media")) {
            add(a, "--ro-bind-try", dir, dir);
        }
        add(a, "--bind", tmp, "/tmp");
        boolean holdsHome = home.startsWith(work);
        if (holdsHome) {
            add(a, "--bind", work, work);
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(home)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (TOOLS.contains(name)) {
                    add(a, "--ro-bind-try", entry, entry);
                } else if (name.startsWith(".") || name.equals(SNAP)) {
                    hide(a, entry);
                }
            }
        }
        for (String nested : NESTED_TOOLS) {
            add(a, "--ro-bind-try", home.resolve(nested), home.resolve(nested));
        }
        add(a, "--bind", cache, home.resolve(".cache"));
        for (String file : CREDENTIALS) {
            hide(a, home.resolve(file));
        }
        for (Path own : List.of(dirs.config, dirs.data, dirs.cache)) {
            if (!own.startsWith(home)) {
                hide(a, own); // Moved with the XDG variables.
            }
        }
        if (!holdsHome) {
            add(a, "--bind", work, work);
        }
        for (Path path : readable) {
            if (Files.exists(path)) {
                add(a, "--ro-bind-try", path.toRealPath(), path.toAbsolutePath());
            }
        }
        for (String variable : List.of("DBUS_SESSION_BUS_ADDRESS", "SSH_AUTH_SOCK", "XAUTHORITY", "DISPLAY",
                "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR")) {
            add(a, "--unsetenv", variable);
        }
        add(a, "--setenv", "npm_config_cache", home.resolve(".cache/npm"));
        add(a, "--setenv", "TMPDIR", "/tmp");
        add(a, "--chdir", work);
        return a;
    }

    private static void hide(List<String> a, Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        Path real = path.toRealPath(); // Mounts go on what a link points to.
        if (Files.isDirectory(real)) {
            add(a, "--tmpfs", real);
        } else {
            add(a, "--ro-bind", "/dev/null", real);
        }
    }

    private static void add(List<String> a, Object... words) {
        for (Object word : words) {
            a.add(word.toString());
        }
    }

    /**
     * The same rule for the file tools, which run outside bubblewrap: why this path is off limits,
     * or null. Only matters when the working directory contains the home directory; otherwise
     * the tools cannot leave it anyway.
     */
    String refuses(Path real, boolean write) {
        if (!real.startsWith(home) || real.equals(home)) {
            return null;
        }
        Path inside = home.relativize(real);
        String first = inside.getName(0).toString();
        if (!first.startsWith(".") && !first.equals(SNAP)) {
            return null;
        }
        boolean tool = TOOLS.contains(first) || NESTED_TOOLS.stream().anyMatch(inside::startsWith);
        if (tool && !write && CREDENTIALS.stream().noneMatch(inside::startsWith)) {
            return null;
        }
        return "hidden files in the home directory are protected";
    }
}
