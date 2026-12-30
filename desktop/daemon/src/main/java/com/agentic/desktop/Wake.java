package com.agentic.desktop;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Has systemd start a program at a certain time, also when the app is closed and after a restart:
 * a timer among the user's own units. Nothing is written until there is something to wake for.
 */
final class Wake {

    private static final DateTimeFormatter CALENDAR = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Path dir;

    Wake(Dirs dirs) {
        dir = dirs.config.resolveSibling("systemd").resolve("user");
    }

    static String at(long millis) {
        return CALENDAR.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }

    /**
     * @param calendar when, as systemd writes it
     * @param catchUp whether to start it late if the computer was off
     * @throws IOException when systemd does not take it; nothing is left behind
     */
    synchronized void plan(String unit, String description, String calendar, boolean catchUp, List<String> command) throws IOException {
        StringBuilder exec = new StringBuilder();
        for (String word : command) {
            exec.append(exec.isEmpty() ? "" : " ").append(quote(word));
        }
        String service = "[Unit]\nDescription=" + line(description) + "\n\n[Service]\nKillMode=process\nExecStart=" + exec + "\n";
        String timer = "[Unit]\nDescription=" + line(description) + "\n\n[Timer]\nOnCalendar=" + calendar
                + "\nAccuracySec=1s\n" + (catchUp ? "Persistent=true\n" : "") + "\n[Install]\nWantedBy=timers.target\n";
        Path timerFile = dir.resolve(unit + ".timer");
        Path serviceFile = dir.resolve(unit + ".service");
        if (same(timerFile, timer) && same(serviceFile, service)) {
            return;
        }
        Files.createDirectories(dir);
        Dirs.write(serviceFile, service);
        Dirs.write(timerFile, timer);
        try {
            systemctl("daemon-reload");
            systemctl("enable", unit + ".timer");
            systemctl("restart", unit + ".timer");
        } catch (IOException e) {
            Files.deleteIfExists(timerFile);
            Files.deleteIfExists(serviceFile);
            throw e;
        }
    }

    /** Runs a program from login on, until {@link #cancel}. */
    synchronized void keep(String unit, String description, List<String> command) throws IOException {
        StringBuilder exec = new StringBuilder();
        for (String word : command) {
            exec.append(exec.isEmpty() ? "" : " ").append(quote(word));
        }
        String service = "[Unit]\nDescription=" + line(description) + "\nPartOf=graphical-session.target\nAfter=graphical-session.target\n"
                + "\n[Service]\nExecStart=" + exec + "\nRestart=on-failure\nRestartSec=5\n\n[Install]\nWantedBy=graphical-session.target\n";
        Path file = dir.resolve(unit + ".service");
        if (same(file, service)) {
            return;
        }
        Files.createDirectories(dir);
        Dirs.write(file, service);
        try {
            systemctl("daemon-reload");
            systemctl("enable", unit + ".service");
            systemctl("restart", unit + ".service");
        } catch (IOException e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    synchronized void cancel(String unit) throws IOException {
        Path timer = dir.resolve(unit + ".timer");
        Path service = dir.resolve(unit + ".service");
        if (!Files.exists(timer) && !Files.exists(service)) {
            return;
        }
        try {
            // Only the timer is stopped: the service may be this very process.
            systemctl("disable", "--now", unit + (Files.exists(timer) ? ".timer" : ".service"));
        } catch (IOException e) {
            System.err.println("could not stop " + unit + ": " + e.getMessage());
        }
        Files.deleteIfExists(timer);
        Files.deleteIfExists(service);
        try {
            systemctl("daemon-reload");
        } catch (IOException e) {
            // It is gone from the disk, so also after the next login.
        }
    }

    /** The timers whose name starts like this: {id, title, when}. One that was missed is removed. */
    synchronized JsonArray list(String prefix) throws IOException {
        JsonArray out = new JsonArray();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> found = Files.newDirectoryStream(dir, prefix + "*.timer")) {
            found.forEach(files::add);
        }
        for (Path file : files) {
            String unit = file.getFileName().toString().replaceAll("\\.timer$", "");
            JsonObject o = new JsonObject();
            o.addProperty("id", unit.substring(prefix.length()));
            for (String line : Files.readAllLines(file)) {
                if (line.startsWith("Description=")) {
                    o.addProperty("title", line.substring(12).replace("%%", "%"));
                } else if (line.startsWith("OnCalendar=")) {
                    o.addProperty("when", line.substring(11).replace(" *-*-*", "").replaceAll(":00$", ""));
                    if (line.matches("OnCalendar=\\d.*") && LocalDateTime.parse(line.substring(11), CALENDAR)
                            .isBefore(LocalDateTime.now().minusMinutes(10))) {
                        o = null; // The computer was off or asleep.
                        break;
                    }
                }
            }
            if (o == null) {
                cancel(unit);
            } else {
                out.add(o);
            }
        }
        return out;
    }

    private static boolean same(Path file, String text) throws IOException {
        return Files.exists(file) && Files.readString(file).equals(text);
    }

    private static String line(String text) {
        return text.replaceAll("\\s+", " ").replace("%", "%%");
    }

    private static String quote(String word) {
        return '"' + word.replace("\\", "\\\\").replace("\"", "\\\"").replace("%", "%%").replace("$", "$$").replace("\n", " ") + '"';
    }

    private static void systemctl(String... args) throws IOException {
        String program = System.getenv("AGENTIC_SYSTEMCTL"); // Tests use one that only takes notes.
        List<String> command = new ArrayList<>(List.of(program == null ? "systemctl" : program, "--user", "--quiet"));
        command.addAll(List.of(args));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String output = new String(p.getInputStream().readAllBytes()).trim();
        try {
            if (!p.waitFor(20, TimeUnit.SECONDS) || p.exitValue() != 0) {
                throw new IOException(output.isEmpty() ? "systemd did not take it" : output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }
}
