package com.agentic.desktop;

import com.agentic.desktop.Conversation.Item;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Lets the agent look up what was said in the user's earlier conversations. */
final class ConversationsTool implements Tool {

    static final String NAME = "conversations";

    private static final String DESCRIPTION = "Look in the user's earlier conversations with you. Use it when they"
            + " refer to something you did or discussed before (\"like last time\", \"the script from yesterday\")"
            + " or when an earlier result would save doing the work again. Actions: \"search\" (query: a few words"
            + " that all have to appear; no query lists the most recent conversations) returns matching"
            + " conversations with their id, date and the matching line; \"read\" (id; optional query to start"
            + " where it matches) returns what was said. Lasting facts belong in memory, not here.";
    private static final int MAX_RESULTS = 8;
    private static final int MAX_READ = 6000;

    private final Store store;
    private final String currentId;
    private final ToolSpec spec;

    ConversationsTool(Store store, String currentId) {
        this.store = store;
        this.currentId = currentId;
        JsonObject props = new JsonObject();
        props.add("action", Args.action("search", "read"));
        props.add("query", Args.text("Words to look for (search), or where to start reading (read)."));
        props.add("id", Args.text("The conversation's id, from a search (read)."));
        spec = new ToolSpec(NAME, DESCRIPTION, Args.params(props));
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) {
        return switch (Args.string(args, "action")) {
            case "search" -> search(Args.string(args, "query").trim());
            case "read" -> read(Args.string(args, "id").trim(), Args.string(args, "query"));
            default -> "Error: action must be \"search\" or \"read\".";
        };
    }

    private static String date(JsonObject header) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(header.get("updatedAt").getAsLong()));
    }

    private static String title(String title) {
        return title == null || title.isEmpty() ? "(untitled)" : title;
    }

    private String search(String query) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        int matches = 0;
        for (JsonObject c : store.find(Args.words(query))) {
            if (c.get("id").getAsString().equals(currentId)) {
                continue;
            }
            matches++;
            if (shown < MAX_RESULTS) {
                shown++;
                sb.append("- id ").append(c.get("id").getAsString()).append(" · ").append(date(c)).append(" · ")
                        .append(title(c.get("title").getAsString()));
                if (c.has("snippet")) {
                    sb.append("\n  ").append(c.get("snippet").getAsString());
                }
                sb.append('\n');
            }
        }
        if (shown == 0) {
            return query.isEmpty() ? "There are no earlier conversations."
                    : "No earlier conversation contains all of: " + query + ". Try fewer or other words.";
        }
        return (query.isEmpty() ? "Most recent conversations" : "Conversations containing \"" + query + "\"")
                + (matches > shown ? " (" + shown + " of " + matches + ", newest first)" : " (newest first)")
                + ":\n" + sb + "Read one with action \"read\" and its id.";
    }

    private String read(String id, String query) {
        Conversation c;
        try {
            c = store.get(id);
        } catch (IOException e) {
            return "Error: no conversation has the id \"" + id + "\". Find it with action \"search\".";
        }
        StringBuilder all = new StringBuilder();
        JsonObject header;
        synchronized (c) {
            header = c.header();
            for (Item item : c.items) {
                boolean said = item.content != null && !item.content.isEmpty();
                if (Item.USER.equals(item.type) && said) {
                    all.append("\nUSER: ").append(item.content.trim()).append('\n');
                } else if (Item.ASSISTANT.equals(item.type) && said) {
                    all.append("\nYOU: ").append(item.content.trim()).append('\n');
                } else if (Item.TOOL.equals(item.type)) {
                    String detail = item.args == null || item.args.equals("{}") ? "" : item.args.replace('\n', ' ').trim();
                    all.append("  [").append(item.name).append(detail.isEmpty() ? "" : ": "
                            + (detail.length() > 160 ? detail.substring(0, 160) + "…" : detail)).append("]\n");
                }
            }
        }
        String text = all.toString().trim();
        int start = 0;
        String[] words = Args.words(query);
        if (words.length > 0 && text.length() > MAX_READ) {
            int at = Store.fold(text).indexOf(words[0]);
            start = Math.max(0, Math.min(at - MAX_READ / 4, text.length() - MAX_READ));
        }
        int end = Math.min(text.length(), start + MAX_READ);
        return "Conversation \"" + title(c.title) + "\", last used " + date(header) + ":\n\n"
                + (start > 0 ? "… (earlier part left out)\n" : "") + text.substring(start, end)
                + (end < text.length() ? "\n… (" + (text.length() - end) + " more characters; read again with a query"
                + " for the part you need)" : "");
    }
}
