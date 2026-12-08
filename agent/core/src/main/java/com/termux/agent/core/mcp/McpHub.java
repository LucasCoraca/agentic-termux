package com.termux.agent.core.mcp;

import com.termux.agent.core.tool.ToolRegistry;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps MCP connections alive between agent runs. {@link #sync} (re)connects what the config
 * asks for; {@link #registerTools} adds every connected server's tools to a run's registry.
 */
public final class McpHub {

    public interface TransportFactory {
        McpTransport create(McpServerConfig config) throws IOException;
    }

    public enum State { DISABLED, CONNECTING, CONNECTED, FAILED }

    /** Snapshot for UIs. */
    public static final class Status {
        public final String name;
        public final State state;
        public final String detail;
        public final int toolCount;
        public final String target;

        Status(String name, State state, String detail, int toolCount, String target) {
            this.name = name;
            this.state = state;
            this.detail = detail;
            this.toolCount = toolCount;
            this.target = target;
        }
    }

    private static final class Entry {
        McpServerConfig config;
        McpClient client;
        List<McpTool> tools = Collections.emptyList();
        State state = State.CONNECTING;
        String detail = "";
    }

    private final TransportFactory factory;
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public McpHub(TransportFactory factory) {
        this.factory = factory;
    }

    /**
     * Applies {@code configs}: closes removed/changed/disabled servers, connects new ones and
     * reconnects dropped ones, in parallel. Blocks up to about {@code timeoutMs}.
     */
    public void sync(List<McpServerConfig> configs, long timeoutMs) {
        List<Thread> work = new ArrayList<>();
        synchronized (this) {
            Map<String, McpServerConfig> wanted = new LinkedHashMap<>();
            for (McpServerConfig c : configs) {
                wanted.put(c.name, c);
            }
            for (java.util.Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Entry> e = it.next();
                McpServerConfig next = wanted.get(e.getKey());
                if (next == null || !sameConnection(e.getValue().config, next) || !next.enabled) {
                    closeQuietly(e.getValue());
                    it.remove();
                }
            }
            for (McpServerConfig c : configs) {
                Entry entry = entries.get(c.name);
                if (entry == null) {
                    entry = new Entry();
                    entry.config = c;
                    entries.put(c.name, entry);
                }
                entry.config = c;
                if (!c.enabled) {
                    entry.state = State.DISABLED;
                    entry.detail = "";
                    continue;
                }
                boolean healthy = entry.client != null && entry.client.isConnected() && !entry.client.toolsChanged();
                if (healthy) {
                    continue;
                }
                final Entry target = entry;
                Thread t = new Thread(() -> connect(target, timeoutMs), "mcp-connect-" + c.name);
                t.setDaemon(true);
                work.add(t);
            }
        }
        for (Thread t : work) {
            t.start();
        }
        long deadline = System.currentTimeMillis() + timeoutMs + 2000;
        for (Thread t : work) {
            try {
                t.join(Math.max(1, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void connect(Entry entry, long timeoutMs) {
        McpClient old;
        synchronized (this) {
            old = entry.client;
            entry.state = State.CONNECTING;
            entry.detail = "";
        }
        McpClient client = old;
        try {
            if (client == null || !client.isConnected()) {
                if (old != null) {
                    old.close();
                }
                client = new McpClient(entry.config.name, factory.create(entry.config));
                client.connect(timeoutMs);
            }
            List<McpTool> tools = new ArrayList<>();
            for (McpClient.ToolInfo info : client.listTools(timeoutMs)) {
                tools.add(new McpTool(client, info));
            }
            synchronized (this) {
                entry.client = client;
                entry.tools = tools;
                entry.state = State.CONNECTED;
                entry.detail = client.serverInfo();
            }
        } catch (Exception e) {
            if (client != null) {
                client.close();
            }
            synchronized (this) {
                entry.client = null;
                entry.tools = Collections.emptyList();
                entry.state = State.FAILED;
                entry.detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
    }

    private static boolean sameConnection(McpServerConfig a, McpServerConfig b) {
        return a.type == b.type && a.command.equals(b.command) && a.env.equals(b.env)
                && eq(a.url, b.url) && a.headers.equals(b.headers);
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** Adds every connected server's tools. Returns how many were added. */
    public synchronized int registerTools(ToolRegistry registry) {
        int n = 0;
        for (Entry e : entries.values()) {
            if (e.state == State.CONNECTED && e.client != null && e.client.isConnected()) {
                for (McpTool tool : e.tools) {
                    registry.add(tool);
                    n++;
                }
            }
        }
        return n;
    }

    /** Server-provided usage notes, for the system prompt. */
    public synchronized String instructions() {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries.values()) {
            if (e.state == State.CONNECTED && e.client != null && !e.client.instructions().trim().isEmpty()) {
                String text = e.client.instructions().trim();
                if (text.length() > 2000) {
                    text = text.substring(0, 2000) + "…";
                }
                sb.append("### MCP server \"").append(e.config.name).append("\"\n").append(text).append("\n\n");
            }
        }
        return sb.toString().trim();
    }

    public synchronized List<Status> statuses() {
        List<Status> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            out.add(new Status(e.config.name, e.state, e.detail, e.tools.size(), e.config.target()));
        }
        return out;
    }

    /** Tool names of one server (empty unless connected). */
    public synchronized List<String> toolNames(String server) {
        List<String> out = new ArrayList<>();
        Entry e = entries.get(server);
        if (e != null) {
            for (McpTool t : e.tools) {
                out.add(t.remoteName());
            }
        }
        return out;
    }

    /** Drops one server's connection so the next sync reconnects it. */
    public synchronized void disconnect(String server) {
        Entry e = entries.get(server);
        if (e != null) {
            closeQuietly(e);
            e.client = null;
            e.tools = Collections.emptyList();
            e.state = State.CONNECTING;
        }
    }

    public synchronized void closeAll() {
        for (Entry e : entries.values()) {
            closeQuietly(e);
        }
        entries.clear();
    }

    private static void closeQuietly(Entry e) {
        if (e.client != null) {
            try {
                e.client.close();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
