package com.agentic.desktop;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;

/** A saved conversation. Guarded by its own monitor. */
final class Conversation {

    static final String ASK = "ask";
    static final String FREE = "free";

    String id;
    String title = "";
    String workDir;
    String mode = ASK;
    long createdAt;
    long updatedAt;
    /** Claude Code's name for it, while Claude Code is the one that knows all of it. */
    String claudeSession;
    List<Item> items = new ArrayList<>();

    /** One thing the chat shows. Fields that do not apply to its type stay null. */
    static final class Item {
        static final String USER = "user";
        static final String ASSISTANT = "assistant";
        static final String TOOL = "tool";
        static final String COMPACTION = "compaction";
        static final String ERROR = "error";

        String type;
        String content;
        /** Assistant: the model's reasoning, and how long it took. */
        String reasoning;
        long thoughtMs;
        /** User: paths of attached files. */
        List<String> attachments;
        /** Tool. */
        String callId;
        String name;
        String args;
        String output;
        String result;
        /** Tool and compaction: running, done, error, denied or stopped. */
        String status;
        /** Tool: files with the pictures it showed the model. */
        List<String> images;
        /** Tool: the sub-agent it started, and what that is doing. */
        String agentId;
        String agentState;

        static Item of(String type) {
            Item item = new Item();
            item.type = type;
            return item;
        }
    }

    /** What the conversation list shows. */
    JsonObject header() {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("title", title);
        o.addProperty("workDir", workDir);
        o.addProperty("mode", mode);
        o.addProperty("updatedAt", updatedAt);
        return o;
    }

    void titleFrom(String text) {
        if (!title.isEmpty()) {
            return;
        }
        String line = text.replaceAll("\\s+", " ").trim();
        title = line.length() > 60 ? line.substring(0, 60).trim() + "…" : line;
    }
}
