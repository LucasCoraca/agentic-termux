package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Map;

/** Lets the agent see which secrets the user saved, and ask the user to enter one. */
public final class SecretsTool implements Tool {

    public static final String NAME = "secrets";

    private static final String DESCRIPTION = "Passwords, tokens, API keys and other private values the user"
            + " keeps for you. You never see a value. To use one, write {{secret:NAME}} where the value"
            + " belongs in another tool's arguments (a shell command, the text to type in the browser, a"
            + " file to write): it is filled in when the tool runs and hidden again in the result. In a shell"
            + " command put it in double quotes, never single quotes: curl -u \"me:{{secret:SITE_PASSWORD}}\"."
            + " Whenever a task needs a password, a sign-in or another private value: first look for a saved"
            + " one with action \"search\" (query: the site, service or account) or \"list\"; if none fits,"
            + " ask the user with action \"request\" right away. Never guess a password, look for one in files"
            + " or pages, or ask the user to type one in the conversation, and do not try to read a value back."
            + " A request takes a name (letters, digits, underscores, e.g. GITHUB_TOKEN), a description saying"
            + " what it is for (the site or service with its address, and which account: it is saved with the"
            + " secret and is how you find it again in later conversations), and optionally a reason telling"
            + " the user why you need it now. For an account you sign in to, add \"login\": true: the user then"
            + " also enters the login name (user name or e-mail), which you are told, while the password"
            + " stays hidden. Request one again if a saved one turns out to be wrong.";

    private final ToolSpec spec = new ToolSpec(NAME, DESCRIPTION, parameters());

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        SecretStore store = context.secrets();
        if (store == null) {
            return "Error: secrets are not available here.";
        }
        String action = string(args, "action");
        if ("list".equals(action) || "search".equals(action)) {
            Map<String, String> saved = store.list();
            if (saved.isEmpty()) {
                return "No secrets are saved. Ask the user for the one you need with action \"request\".";
            }
            String query = "search".equals(action) ? string(args, "query") : null;
            java.util.List<String> names = query == null || query.trim().isEmpty()
                    ? new java.util.ArrayList<>(saved.keySet()) : search(store, saved, query);
            if (names.isEmpty()) {
                return "No saved secret matches \"" + query.trim() + "\" (" + saved.size() + " saved; action \"list\""
                        + " shows them all). If none of them is the one, ask the user with action \"request\".";
            }
            StringBuilder sb = new StringBuilder(query == null || query.trim().isEmpty()
                    ? "Saved secrets (use as {{secret:NAME}}):\n"
                    : "Saved secrets matching \"" + query.trim() + "\", best first (use as {{secret:NAME}}):\n");
            for (String name : names) {
                sb.append("- ").append(name);
                String note = saved.get(name);
                if (note != null && !note.trim().isEmpty()) {
                    sb.append(": ").append(note.trim());
                }
                String login = store.login(name);
                if (login != null && !login.isEmpty()) {
                    sb.append(" (login name: ").append(login).append(')');
                }
                sb.append('\n');
            }
            return sb.toString();
        }
        if ("request".equals(action)) {
            String name = Secrets.normalize(string(args, "name"));
            if (name == null) {
                return "Error: give the secret a name (letters, digits, underscores).";
            }
            String description = string(args, "description");
            if (description == null || description.trim().isEmpty()) {
                return "Error: give a description of what " + name + " is for (the site or service and the account)."
                        + " It is saved with the secret, and it is how you find it again later.";
            }
            String reason = string(args, "reason");
            boolean withLogin = args.has("login") && args.get("login").isJsonPrimitive() && args.get("login").getAsBoolean();
            if (store.request(name, description.trim(), reason == null ? "" : reason.trim(), withLogin)) {
                String login = store.login(name);
                return "The user entered it. " + (login == null || login.isEmpty() ? "" : "The login name is " + login
                        + " (not hidden). ") + "Use the " + (withLogin ? "password" : "value") + " as "
                        + Secrets.placeholder(name) + ".";
            }
            return "The user did not enter " + name + ". Go on without it, or tell the user what you could not do.";
        }
        return "Error: action must be \"search\", \"list\" or \"request\".";
    }

    /**
     * The saved secrets whose name, description or login name contain words of the query, those
     * matching more of its words first.
     */
    private static java.util.List<String> search(SecretStore store, Map<String, String> saved, String query) {
        String[] words = query.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}]+");
        final Map<String, Integer> scores = new java.util.HashMap<>();
        for (Map.Entry<String, String> entry : saved.entrySet()) {
            String login = store.login(entry.getKey());
            String text = (entry.getKey().replace('_', ' ') + " " + entry.getKey() + " "
                    + (entry.getValue() == null ? "" : entry.getValue()) + " " + (login == null ? "" : login))
                    .toLowerCase(java.util.Locale.ROOT);
            int score = 0;
            for (String word : words) {
                if (word.length() >= 2 && text.contains(word)) {
                    score++;
                }
            }
            if (score > 0) {
                scores.put(entry.getKey(), score);
            }
        }
        java.util.List<String> names = new java.util.ArrayList<>(scores.keySet());
        names.sort((a, b) -> scores.get(b) != scores.get(a).intValue() ? scores.get(b) - scores.get(a) : a.compareTo(b));
        return names;
    }

    private static String string(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive() ? args.get(key).getAsString() : null;
    }

    private static JsonObject parameters() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        JsonArray actions = new JsonArray();
        actions.add("search");
        actions.add("list");
        actions.add("request");
        action.add("enum", actions);
        properties.add("action", action);
        JsonObject name = new JsonObject();
        name.addProperty("type", "string");
        name.addProperty("description", "For request: the secret's name, e.g. GITHUB_TOKEN.");
        properties.add("name", name);
        JsonObject query = new JsonObject();
        query.addProperty("type", "string");
        query.addProperty("description", "For search: the site, service or account you need a secret for.");
        properties.add("query", query);
        JsonObject description = new JsonObject();
        description.addProperty("type", "string");
        description.addProperty("description", "For request (required): what the secret is for, e.g. \"GitHub account,"
                + " github.com sign-in\". Saved with it and used to find it again.");
        properties.add("description", description);
        JsonObject reason = new JsonObject();
        reason.addProperty("type", "string");
        reason.addProperty("description", "For request: why you need it now. The user reads this.");
        properties.add("reason", reason);
        JsonObject login = new JsonObject();
        login.addProperty("type", "boolean");
        login.addProperty("description", "For request: true to also ask for the account's login name (user name or e-mail).");
        properties.add("login", login);
        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("action");
        schema.add("required", required);
        return schema;
    }
}
