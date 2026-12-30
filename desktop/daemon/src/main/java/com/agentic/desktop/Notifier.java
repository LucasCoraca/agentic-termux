package com.agentic.desktop;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Desktop notifications, for when no window shows the conversation. Clicking one opens it. */
final class Notifier {

    /** The command that opens the app; null in development without a launcher. */
    private final String launcher;
    private final String icon;
    /** Conversations with a notification that may still be there. */
    private final Set<String> shown = ConcurrentHashMap.newKeySet();

    Notifier(String launcher, String icon) {
        this.launcher = launcher;
        this.icon = icon == null || !Path.of(icon).toFile().isFile() ? "dialog-information" : icon;
    }

    void show(String conversationId, String title, String text) {
        JsonObject o = new JsonObject();
        o.addProperty("title", title);
        o.addProperty("text", plain(text));
        o.addProperty("icon", icon);
        o.addProperty("conversation", conversationId);
        o.addProperty("launcher", launcher);
        send(o);
        shown.add(conversationId);
    }

    /** Takes away what was shown about a conversation: the user is looking at it now. */
    void dismiss(String conversationId) {
        if (conversationId != null && shown.remove(conversationId)) {
            JsonObject o = new JsonObject();
            o.addProperty("dismiss", conversationId);
            send(o);
        }
    }

    private static void send(JsonObject request) {
        if (!Helper.hasSession()) {
            return;
        }
        try {
            // It outlives this process, to hear about the click.
            Process p = new ProcessBuilder("python3", "-I", Helper.file("notify.py").toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (OutputStream out = p.getOutputStream()) {
                out.write(request.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            System.err.println("no notification: " + e.getMessage());
        }
    }

    /** The start of a reply without its Markdown. */
    static String plain(String text) {
        String flat = text.replaceAll("(?m)^\\s*(```.*|#+\\s*|>\\s*)", "").replaceAll("\\*\\*|`", "")
                .replaceAll("\\s+", " ").trim();
        return flat.length() > 200 ? flat.substring(0, 200) + "…" : flat;
    }
}
