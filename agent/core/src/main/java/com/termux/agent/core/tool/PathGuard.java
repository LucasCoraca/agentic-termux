package com.termux.agent.core.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * Resolves a tool path inside the working directory. Compares real paths, so an alias of the
 * working directory (Android's /data/data and /data/user/0, bind mounts or links) is accepted and a symlink pointing
 * outside of it is not.
 */
public final class PathGuard {

    private PathGuard() {
    }

    /**
     * Like {@link #resolve(String, String)}, but an absolute path may also point inside one of
     * {@code extraDirs} (e.g. attachments and skills kept outside the working directory).
     */
    public static Path resolve(String workingDir, List<String> extraDirs, String path) throws IOException {
        try {
            return resolve(workingDir, path);
        } catch (SecurityException e) {
            if (extraDirs != null && Paths.get(path).isAbsolute()) {
                for (String dir : extraDirs) {
                    try {
                        return resolve(dir, path);
                    } catch (SecurityException ignored) {
                    }
                }
            }
            throw e;
        }
    }

    static Path resolve(String workingDir, String path) throws IOException {
        Path base = real(Paths.get(workingDir).toAbsolutePath().normalize());
        Path target = real(base.resolve(path).normalize());
        if (target.startsWith(base)) {
            return target;
        }
        // Same directory under another name: Android bind-mounts /data/user/0 and /data/data,
        // so their real paths differ. Find the working directory among the ancestors by identity.
        for (Path p = target; p != null; p = p.getParent()) {
            if (Files.exists(p) && Files.isSameFile(p, base)) {
                return base.resolve(p.relativize(target));
            }
        }
        throw new SecurityException("path is outside the working directory (" + workingDir + "): " + path
                + ". The file tools only work inside it; use the shell for other locations.");
    }

    /** Real path of {@code p}, or of its nearest existing ancestor plus the rest when missing. */
    private static Path real(Path p) throws IOException {
        if (Files.exists(p)) {
            return p.toRealPath();
        }
        Path parent = p.getParent();
        return parent == null ? p : real(parent).resolve(p.getFileName());
    }
}
