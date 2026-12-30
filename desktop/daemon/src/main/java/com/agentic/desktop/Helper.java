package com.agentic.desktop;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Small Python programs for what Java cannot reach: the keyring, the calendar, the desktop. */
final class Helper {

    private Helper() {
    }

    static Path file(String name) {
        String dir = System.getenv("AGENTIC_HELPERS");
        return Path.of(dir == null ? "daemon/helpers" : dir, name);
    }

    /** Whether there is a session to talk to. Without this check some libraries start one of their own. */
    static boolean hasSession() {
        String address = System.getenv("DBUS_SESSION_BUS_ADDRESS");
        String run = System.getenv("XDG_RUNTIME_DIR");
        return address != null && !address.isEmpty() || run != null && Files.exists(Path.of(run, "bus"));
    }

    /** Sends a request to a helper and returns its answer. What it reports as an error is thrown. */
    static JsonObject call(String name, JsonObject request, int seconds) throws IOException {
        if (!hasSession()) {
            throw new IOException("there is no desktop session");
        }
        Process p = new ProcessBuilder("python3", "-I", file(name).toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        Thread limit = new Thread(() -> {
            try {
                if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                p.destroyForcibly();
            }
        }, "helper-limit");
        limit.setDaemon(true);
        limit.start();
        try {
            try (OutputStream out = p.getOutputStream()) {
                out.write(request.toString().getBytes(StandardCharsets.UTF_8));
            }
            String answer = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o;
            try {
                o = JsonParser.parseString(answer).getAsJsonObject();
            } catch (RuntimeException e) {
                throw new IOException("it did not answer"); // Not what it said: that could be private.
            }
            if (o.has("error")) {
                throw new IOException(o.get("error").getAsString());
            }
            return o;
        } finally {
            limit.interrupt();
        }
    }
}
