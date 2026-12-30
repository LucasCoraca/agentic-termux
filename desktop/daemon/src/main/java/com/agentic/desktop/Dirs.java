package com.agentic.desktop;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;

/** Where things live, following the XDG base directories. */
final class Dirs {

    static final String APP = "agentic-desktop";

    final Path home;
    final Path config;
    final Path data;
    final Path cache;
    final Path runtime;

    Dirs(Path home, Path config, Path data, Path cache, Path runtime) {
        this.home = home;
        this.config = config;
        this.data = data;
        this.cache = cache;
        this.runtime = runtime;
    }

    static Dirs fromEnvironment() {
        Path home = Path.of(System.getProperty("user.home"));
        Path cache = xdg("XDG_CACHE_HOME", home.resolve(".cache"));
        String run = System.getenv("XDG_RUNTIME_DIR");
        Path runtime = run == null || run.isEmpty() ? cache.resolve("run") : Path.of(run, APP);
        return new Dirs(home,
                xdg("XDG_CONFIG_HOME", home.resolve(".config")),
                xdg("XDG_DATA_HOME", home.resolve(".local/share")),
                cache, runtime);
    }

    private static Path xdg(String variable, Path fallback) {
        String value = System.getenv(variable);
        return (value == null || value.isEmpty() ? fallback : Path.of(value)).resolve(APP);
    }

    /** MCP servers, skills and memory: the same layout as on the phone. */
    Path agent() {
        return home.resolve(".agent");
    }

    Path attachments() {
        return data.resolve("attachments");
    }

    /** Creates a directory only the user can enter. */
    static void makePrivate(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    }

    /** Replaces a file in one step, readable by the user only. */
    static void write(Path file, String text) throws IOException {
        Path tmp = Files.createTempFile(file.getParent(), "." + file.getFileName(), ".tmp");
        try {
            Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
