package com.agentic.desktop;

import com.agentic.desktop.Conversation.Item;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.session.Session;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Rebuilds what the model has seen from a saved conversation, after a restart or a roll back.
 * Tool activity comes back as real calls with their results, the shape a live session has.
 */
final class History {

    /** Tool output kept per call; the model needs the gist. */
    private static final int MAX_RESULT = 2000;
    /** Only the newest messages with images get them back. */
    private static final int MAX_IMAGE_MESSAGES = 3;
    private static final long MAX_IMAGE = 8L * 1024 * 1024;

    private History() {
    }

    static void restore(List<Item> items, Session session) {
        int start = 0;
        String summary = "";
        for (int i = items.size() - 1; i >= 0; i--) {
            Item item = items.get(i);
            if (Item.COMPACTION.equals(item.type) && "done".equals(item.status) && !empty(item.content)) {
                start = i + 1;
                summary = item.content;
                break;
            }
        }
        int firstWithImages = items.size();
        int found = 0;
        for (int i = items.size() - 1; i >= start && found < MAX_IMAGE_MESSAGES; i--) {
            if (Item.USER.equals(items.get(i).type) && !images(items.get(i).attachments).isEmpty()) {
                firstWithImages = i;
                found++;
            }
        }
        List<Message> messages = new ArrayList<>();
        Turn turn = new Turn();
        for (int i = start; i < items.size(); i++) {
            Item item = items.get(i);
            switch (item.type) {
                case Item.USER -> {
                    turn.flush(messages);
                    messages.add(Message.user(withAttachments(item.content, item.attachments),
                            i >= firstWithImages ? dataUrls(item.attachments) : null));
                }
                case Item.ASSISTANT -> {
                    if (!empty(item.content)) {
                        if (!turn.calls.isEmpty()) {
                            turn.flush(messages); // Text after results starts the next message.
                        }
                        turn.text.append(turn.text.length() == 0 ? "" : "\n\n").append(item.content.trim());
                    }
                }
                case Item.TOOL -> {
                    String id = empty(item.callId) ? "restored_" + i : item.callId;
                    String result = empty(item.result) ? "(no result: the run was interrupted)" : item.result.trim();
                    if (result.length() > MAX_RESULT) {
                        result = result.substring(0, MAX_RESULT) + "\n… (" + (result.length() - MAX_RESULT) + " more characters)";
                    }
                    turn.calls.add(new ToolCall(id, item.name, item.args));
                    turn.results.add(Message.toolResult(id, result));
                }
                default -> {
                    // Compactions and errors are only for the screen.
                }
            }
        }
        turn.flush(messages);
        session.compact(summary, messages);
    }

    /** The message as the model gets it: the text, then where the attached files are. */
    static String withAttachments(String text, List<String> paths) {
        String typed = text == null ? "" : text;
        if (paths == null || paths.isEmpty()) {
            return typed;
        }
        StringBuilder sb = new StringBuilder(typed.trim());
        sb.append(sb.length() == 0 ? "" : "\n\n").append("[Attached files]\n");
        for (String path : paths) {
            sb.append("- ").append(path);
            try {
                sb.append(" (").append(Math.max(1, Files.size(Path.of(path)) / 1024)).append(" KB)");
            } catch (IOException e) {
                sb.append(" (no longer there)");
            }
            sb.append('\n');
        }
        return sb.append("The files are saved at these paths; open them with your tools when needed.").toString();
    }

    static List<String> dataUrls(List<String> paths) {
        List<String> urls = new ArrayList<>();
        for (String path : images(paths)) {
            try {
                Path file = Path.of(path);
                if (Files.size(file) <= MAX_IMAGE) {
                    urls.add("data:" + mime(path) + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
                }
            } catch (IOException e) {
                System.err.println("image not attached: " + path + ": " + e);
            }
        }
        return urls;
    }

    private static List<String> images(List<String> paths) {
        List<String> images = new ArrayList<>();
        for (String path : paths == null ? List.<String>of() : paths) {
            if (mime(path) != null) {
                images.add(path);
            }
        }
        return images;
    }

    private static String mime(String path) {
        String name = path.toLowerCase(Locale.ROOT);
        return name.endsWith(".png") ? "image/png" : name.endsWith(".jpg") || name.endsWith(".jpeg") ? "image/jpeg"
                : name.endsWith(".webp") ? "image/webp" : name.endsWith(".gif") ? "image/gif" : null;
    }

    private static boolean empty(String s) {
        return s == null || s.isEmpty();
    }

    /** One model message being rebuilt: its text, the tools it called, and their results. */
    private static final class Turn {
        final StringBuilder text = new StringBuilder();
        final List<ToolCall> calls = new ArrayList<>();
        final List<Message> results = new ArrayList<>();

        void flush(List<Message> out) {
            if (text.length() > 0 || !calls.isEmpty()) {
                out.add(Message.assistant(text.toString(), calls));
                out.addAll(results);
            }
            text.setLength(0);
            calls.clear();
            results.clear();
        }
    }
}
