package com.termux.app;

import android.content.Context;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Lets the agent look up what was said in the user's earlier conversations. */
public final class AgentConversationsTool implements Tool {

    public static final String NAME = "conversations";

    private static final String DESCRIPTION = "Look in the user's earlier conversations with you. Use it when they"
            + " refer to something you did or discussed before (\"like last time\", \"the script from yesterday\")"
            + " or when an earlier result would save doing the work again. Actions: \"search\" (query: a few words"
            + " that all have to appear; no query lists the most recent conversations) returns matching"
            + " conversations with their id, date and the matching line; \"read\" (id; optional query to start"
            + " where it matches) returns what was said. Lasting facts belong in memory, not here.";

    private static final int MAX_RESULTS = 8;
    private static final int MAX_READ = 6000;

    private final Context context;
    private final String currentId;
    private final ToolSpec spec = new ToolSpec(NAME, DESCRIPTION, parameters());

    public AgentConversationsTool(Context context, String currentConversationId) {
        this.context = context.getApplicationContext();
        this.currentId = currentConversationId;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext toolContext) {
        String action = string(args, "action");
        List<AgentConversations.Conversation> all = AgentConversations.load(context);
        SimpleDateFormat date = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        if ("search".equals(action)) {
            String query = string(args, "query").trim();
            StringBuilder sb = new StringBuilder();
            int shown = 0, matches = 0;
            for (AgentConversationSearch.Result r : AgentConversationSearch.search(all, query)) {
                if (r.conversation.id.equals(currentId) || r.conversation.items.isEmpty()) {
                    continue;
                }
                matches++;
                if (shown >= MAX_RESULTS) {
                    continue;
                }
                shown++;
                sb.append("- id ").append(r.conversation.id).append(" · ").append(date.format(new Date(r.conversation.updatedAt)))
                        .append(" · ").append(title(r.conversation));
                if (r.snippet != null && !r.snippet.isEmpty()) {
                    sb.append("\n  ").append(r.snippet);
                }
                sb.append('\n');
            }
            if (shown == 0) {
                return query.isEmpty() ? "There are no earlier conversations."
                        : "No earlier conversation contains all of: " + query + ". Try fewer or other words.";
            }
            return (query.isEmpty() ? "Most recent conversations" : "Conversations containing \"" + query + "\"")
                    + (matches > shown ? " (" + shown + " of " + matches + ", newest first)" : " (newest first)")
                    + ":\n" + sb + "Read one with action \"read\" and its id.";
        }
        if ("read".equals(action)) {
            String id = string(args, "id").trim();
            for (AgentConversations.Conversation c : all) {
                if (c.id.equals(id)) {
                    return read(c, string(args, "query"), date);
                }
            }
            return "Error: no conversation has the id \"" + id + "\". Find it with action \"search\".";
        }
        return "Error: action must be \"search\" or \"read\".";
    }

    private static String title(AgentConversations.Conversation c) {
        return c.title == null || c.title.isEmpty() ? "(untitled)" : c.title;
    }

    private static String read(AgentConversations.Conversation c, String query, SimpleDateFormat date) {
        StringBuilder all = new StringBuilder();
        for (AgentConversations.Item item : c.items) {
            if ("user".equals(item.type) && !item.content.isEmpty()) {
                all.append("\nUSER: ").append(item.content.trim()).append('\n');
            } else if ("assistant".equals(item.type) && !item.content.isEmpty()) {
                all.append("\nYOU: ").append(item.content.trim()).append('\n');
            } else if ("tool".equals(item.type)) {
                String detail = item.detail == null ? "" : item.detail.replace('\n', ' ').trim();
                all.append("  [").append(item.name).append(detail.isEmpty() ? "" : ": "
                        + (detail.length() > 160 ? detail.substring(0, 160) + "…" : detail)).append("]\n");
            }
        }
        String text = all.toString().trim();
        int start = 0;
        String[] terms = AgentConversationSearch.terms(query);
        if (terms.length > 0 && text.length() > MAX_READ) {
            int at = AgentConversationSearch.fold(text).indexOf(terms[0]);
            start = Math.max(0, Math.min(at - MAX_READ / 4, text.length() - MAX_READ));
        }
        int end = Math.min(text.length(), start + MAX_READ);
        return "Conversation \"" + title(c) + "\", last used " + date.format(new Date(c.updatedAt)) + ":\n\n"
                + (start > 0 ? "… (earlier part left out)\n" : "") + text.substring(start, end)
                + (end < text.length() ? "\n… (" + (text.length() - end) + " more characters; read again with a query"
                + " for the part you need)" : "");
    }

    private static String string(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : "";
    }

    private static JsonObject parameters() {
        JsonObject props = new JsonObject();
        JsonObject action = text("What to do.");
        JsonArray actions = new JsonArray();
        actions.add("search");
        actions.add("read");
        action.add("enum", actions);
        props.add("action", action);
        props.add("query", text("Words to look for (search), or where to start reading (read)."));
        props.add("id", text("The conversation's id, from a search (read)."));
        JsonArray required = new JsonArray();
        required.add("action");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        params.add("properties", props);
        params.add("required", required);
        return params;
    }

    private static JsonObject text(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", description);
        return o;
    }
}
