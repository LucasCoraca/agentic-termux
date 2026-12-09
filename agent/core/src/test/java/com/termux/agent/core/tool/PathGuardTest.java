package com.termux.agent.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PathGuardTest {

    @TempDir
    Path tmp;

    @Test
    void acceptsAbsolutePathThroughAliasOfWorkingDir() throws Exception {
        Path real = Files.createDirectories(tmp.resolve("user/0/files"));
        Files.write(real.resolve("a.txt"), "x".getBytes());
        Path alias = Files.createSymbolicLink(tmp.resolve("data"), tmp.resolve("user/0"));
        // Working dir given as the real path, file named through the alias (and vice versa).
        Path viaAlias = alias.resolve("files/a.txt");
        assertEquals(real.resolve("a.txt").toRealPath(), PathGuard.resolve(real.toString(), viaAlias.toString()));
        assertEquals(real.resolve("a.txt").toRealPath(), PathGuard.resolve(alias.resolve("files").toString(), "a.txt"));
        // New files resolve too.
        assertEquals(real.toRealPath().resolve("new/b.txt"), PathGuard.resolve(real.toString(), "new/b.txt"));
    }

    @Test
    void rejectsEscapes() throws Exception {
        Path work = Files.createDirectories(tmp.resolve("work"));
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.createSymbolicLink(work.resolve("link"), outside);
        assertThrows(SecurityException.class, () -> PathGuard.resolve(work.toString(), "../outside/x"));
        assertThrows(SecurityException.class, () -> PathGuard.resolve(work.toString(), "link/x"));
        assertThrows(SecurityException.class, () -> PathGuard.resolve(work.toString(), "/etc/passwd"));
    }

    @Test
    void extraDirsAllowAbsolutePathsOnly() throws Exception {
        Path work = Files.createDirectories(tmp.resolve("home/project"));
        Path attachments = Files.createDirectories(tmp.resolve("home/attachments"));
        Files.write(attachments.resolve("a.png"), "x".getBytes());
        java.util.List<String> extra = Collections.singletonList(attachments.toString());
        assertEquals(attachments.resolve("a.png").toRealPath(),
                PathGuard.resolve(work.toString(), extra, attachments.resolve("a.png").toString()));
        assertEquals(work.toRealPath().resolve("b.txt"), PathGuard.resolve(work.toString(), extra, "b.txt"));
        // Relative paths stay relative to the working directory, and other places stay closed.
        assertThrows(SecurityException.class, () -> PathGuard.resolve(work.toString(), extra, "../attachments/a.png"));
        assertThrows(SecurityException.class, () -> PathGuard.resolve(work.toString(), extra, tmp.resolve("home/x").toString()));
    }
}
