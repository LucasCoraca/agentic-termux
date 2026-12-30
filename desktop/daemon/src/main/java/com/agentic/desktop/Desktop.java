package com.agentic.desktop;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.ToolRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Calendar, notifications, alarms, the desktop, and earlier conversations. */
final class Desktop implements Feature {

    private static final String WATCHER = "agentic-notifications";

    private final Host host;
    private final Wake wake;
    private final Path seen;
    /** Watches notifications itself when systemd cannot: then only while this process runs. */
    private Process watcher;

    Desktop(Host host) {
        this.host = host;
        this.wake = new Wake(host.dirs());
        this.seen = host.dirs().runtime.resolve("notifications.json");
        host.method("desktop.access", p -> {
            allow(p);
            return JsonNull.INSTANCE;
        });
        host.method("alarms.list", p -> wake.list(AlarmTool.PREFIX));
        host.method("alarms.cancel", p -> {
            AlarmTool.cancel(wake, p.get("id").getAsString());
            return wake.list(AlarmTool.PREFIX);
        });
        if (host.settings().data().notifications) {
            host.threads().execute(() -> watch(true));
        }
    }

    private void allow(JsonObject p) throws IOException {
        Settings settings = host.settings();
        synchronized (settings) {
            if (p.has("calendar")) {
                settings.data().calendar = p.get("calendar").getAsBoolean();
            }
            if (p.has("camera")) {
                settings.data().camera = p.get("camera").getAsBoolean();
            }
            if (p.has("location")) {
                settings.data().location = p.get("location").getAsBoolean();
            }
            if (p.has("notifications")) {
                settings.data().notifications = p.get("notifications").getAsBoolean();
            }
            settings.save();
        }
        if (p.has("notifications")) {
            watch(p.get("notifications").getAsBoolean());
        }
        host.settingsChanged();
    }

    private synchronized void watch(boolean on) {
        List<String> command = List.of("/usr/bin/env", "python3", "-I", Helper.file("notifications.py").toAbsolutePath().toString(),
                seen.toString());
        try {
            if (!on) {
                wake.cancel(WATCHER);
                close();
                Files.deleteIfExists(seen);
                return;
            }
            try {
                wake.keep(WATCHER, "Keeps recent notifications for the agent", command);
            } catch (IOException e) {
                System.err.println("notifications are only read while the agent is open: " + e.getMessage());
                if (Helper.hasSession() && (watcher == null || !watcher.isAlive())) {
                    watcher = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                }
            }
        } catch (IOException e) {
            System.err.println("notifications: " + e.getMessage());
        }
    }

    private boolean has(String what) {
        Settings.Data data = host.settings().data();
        return switch (what) {
            case "calendar" -> data.calendar;
            case "camera" -> data.camera;
            case "location" -> data.location;
            default -> false;
        };
    }

    /** As the phone does: the first use asks, in free mode too, and the answer stays. */
    private boolean allowed(Run run, String what) {
        if (!has(what) && run.routine == null) {
            JsonObject q = new JsonObject();
            q.addProperty("what", what);
            if (run.askFor("access", q).isPresent()) {
                JsonObject yes = new JsonObject();
                yes.addProperty(what, true);
                try {
                    allow(yes);
                } catch (IOException e) {
                    return false;
                }
            }
        }
        return has(what);
    }

    @Override
    public void tools(ToolRegistry registry, Run run) {
        Settings settings = host.settings();
        registry.add(new ConversationsTool(host.store(), run.conversation.id));
        registry.add(new CalendarTool(() -> allowed(run, "calendar")));
        registry.add(new NotificationsTool(seen, () -> settings.data().notifications));
        registry.add(new DesktopTool(run.conversation.workDir, what -> allowed(run, what)));
        if (run.routine == null) {
            registry.add(new AlarmTool(wake));
        }
    }

    @Override
    public boolean harmless(String tool) {
        return ConversationsTool.NAME.equals(tool);
    }

    @Override
    public synchronized void close() {
        if (watcher != null) {
            watcher.descendants().forEach(ProcessHandle::destroy);
            watcher.destroy();
            watcher = null;
        }
    }
}
