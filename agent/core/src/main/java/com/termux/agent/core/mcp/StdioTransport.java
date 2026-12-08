package com.termux.agent.core.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** MCP over a child process' stdin/stdout: one JSON-RPC message per line. */
public final class StdioTransport implements McpTransport {

    private final List<String> argv;
    private final Map<String, String> env;
    private final File cwd;
    private final StringBuilder stderrTail = new StringBuilder();
    private Process process;
    private OutputStream stdin;
    private volatile boolean closed;

    /** @param env full environment for the child (replaces the inherited one) or null to inherit. */
    public StdioTransport(List<String> argv, Map<String, String> env, File cwd) {
        this.argv = argv;
        this.env = env;
        this.cwd = cwd;
    }

    @Override
    public void start(Receiver receiver) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (env != null) {
            pb.environment().clear();
            pb.environment().putAll(env);
        }
        if (cwd != null && cwd.isDirectory()) {
            pb.directory(cwd);
        }
        process = pb.start();
        stdin = process.getOutputStream();
        final InputStream stdout = process.getInputStream();
        final InputStream stderr = process.getErrorStream();
        Thread reader = new Thread(() -> {
            String reason = "server exited";
            try (BufferedReader in = new BufferedReader(new InputStreamReader(stdout, StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    line = line.trim();
                    if (!line.startsWith("{")) {
                        continue; // Some servers print banners to stdout; ignore non-JSON lines.
                    }
                    try {
                        JsonElement e = JsonParser.parseString(line);
                        if (e.isJsonObject()) {
                            receiver.onMessage(e.getAsJsonObject());
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
            } catch (IOException e) {
                reason = e.getMessage();
            }
            if (!closed) {
                try {
                    process.waitFor();
                    reason = "server exited with code " + process.exitValue();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            receiver.onClosed(reason);
        }, "mcp-stdout");
        reader.setDaemon(true);
        reader.start();
        Thread errors = new Thread(() -> {
            byte[] buf = new byte[4096];
            try {
                int n;
                while ((n = stderr.read(buf)) != -1) {
                    synchronized (stderrTail) {
                        stderrTail.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        if (stderrTail.length() > 4000) {
                            stderrTail.delete(0, stderrTail.length() - 4000);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "mcp-stderr");
        errors.setDaemon(true);
        errors.start();
    }

    @Override
    public synchronized void send(JsonObject message) throws IOException {
        if (stdin == null || closed) {
            throw new IOException("server is not running");
        }
        stdin.write((message.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
    }

    @Override
    public void close() {
        closed = true;
        if (process != null) {
            try {
                stdin.close();
            } catch (IOException ignored) {
            }
            process.destroy();
        }
    }

    @Override
    public String diagnostics() {
        synchronized (stderrTail) {
            String s = stderrTail.toString().trim();
            int cut = s.length() > 600 ? s.length() - 600 : 0;
            return s.substring(cut);
        }
    }
}
