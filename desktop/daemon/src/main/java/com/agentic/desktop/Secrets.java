package com.agentic.desktop;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.tool.SecretStore;
import com.termux.agent.core.tool.SecretsTool;
import com.termux.agent.core.tool.ToolRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Passwords and keys the agent can use by name without seeing them. Values are in the system
 * keyring; what they are for and the login names, which the agent may know, are in a file.
 */
final class Secrets implements Feature, Settings.Keys {

    private static final String SECRET = "secret";
    private static final String PROVIDER = "provider";
    private static final Pattern EXPORT = Pattern.compile("\\Aexport (AGENT_SECRET_[A-Z0-9_]+)='((?:[^']|'\\\\'')*)'\n");

    private static final class About {
        String note = "";
        String login = "";
    }

    private final Host host;
    private final Path file;
    private final Gson gson = new Gson();
    private final Map<String, About> about = new TreeMap<>();
    /** Null until they are needed: reading them may ask the user to unlock the keyring. */
    private Map<String, String> values;
    /** Per conversation: the secrets its tools may use without asking each time. */
    private final Map<String, Set<String>> allowed = new ConcurrentHashMap<>();

    Secrets(Host host) {
        this.host = host;
        this.file = host.dirs().config.resolve("secrets.json");
        try {
            Map<String, About> saved = gson.fromJson(Files.readString(file), new TypeToken<Map<String, About>>() { }.getType());
            if (saved != null) {
                about.putAll(saved);
            }
        } catch (IOException | RuntimeException e) {
            // None saved.
        }
        host.method("secrets.list", p -> list());
        host.method("secrets.save", p -> {
            String name = com.termux.agent.core.tool.Secrets.normalize(Args.string(p, "name"));
            if (name == null) {
                throw new IllegalArgumentException("Give it a name first");
            }
            boolean known;
            synchronized (this) {
                known = about.containsKey(name);
            }
            if (p.has("new") && p.get("new").getAsBoolean() && known) {
                throw new IllegalArgumentException(name + " is already saved. Open it to change it.");
            }
            String value = Args.string(p, "value");
            if (value.isEmpty() && !known) {
                throw new IllegalArgumentException("Enter the value first");
            }
            save(name, value, Args.string(p, "note"), Args.string(p, "login"));
            return gson.toJsonTree(name);
        });
        host.method("secrets.delete", p -> {
            delete(p.get("name").getAsString());
            return JsonNull.INSTANCE;
        });
        host.settings().useKeyring(this);
        host.threads().execute(() -> {
            if (ready()) {
                host.settings().moveKeys();
            }
        });
    }

    // ------------------------------------------------------------------ keyring

    private static JsonObject keyring(String op, String kind, String name, String value) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("op", op);
        o.addProperty("kind", kind);
        o.addProperty("name", name);
        o.addProperty("label", name);
        o.addProperty("value", value);
        try {
            return Helper.call("keyring.py", o, 180); // The user may be typing the keyring's password.
        } catch (IOException e) {
            throw new IOException("The system keyring could not be used: " + e.getMessage(), e);
        }
    }

    private static boolean ready() {
        try {
            return keyring("status", null, null, null).get("ready").getAsBoolean();
        } catch (IOException e) {
            return false;
        }
    }

    private static Map<String, String> load(String kind) throws IOException {
        Map<String, String> found = new HashMap<>();
        for (Map.Entry<String, JsonElement> e : keyring("load", kind, null, null).getAsJsonObject("values").entrySet()) {
            found.put(e.getKey(), e.getValue().getAsString());
        }
        return found;
    }

    @Override
    public Map<String, String> read() throws IOException {
        return load(PROVIDER);
    }

    @Override
    public void write(String provider, String key) throws IOException {
        keyring("save", PROVIDER, provider, key);
        if (!key.equals(load(PROVIDER).get(provider))) {
            throw new IOException("The system keyring did not keep the key");
        }
    }

    @Override
    public void remove(String provider) throws IOException {
        keyring("delete", PROVIDER, provider, null);
    }

    @Override
    public boolean usable() {
        return ready();
    }

    // ------------------------------------------------------------------ secrets

    private synchronized JsonArray list() {
        JsonArray out = new JsonArray();
        about.forEach((name, a) -> {
            JsonObject o = new JsonObject();
            o.addProperty("name", name);
            o.addProperty("note", a.note);
            o.addProperty("login", a.login);
            out.add(o);
        });
        return out;
    }

    /** An empty value keeps the one there is. */
    private synchronized void save(String name, String value, String note, String login) throws IOException {
        if (!value.isEmpty()) {
            keyring("save", SECRET, name, value);
            if (values == null && about.isEmpty()) {
                values = new HashMap<>();
            }
            if (values != null) {
                values.put(name, value);
            }
        }
        About a = new About();
        a.note = note.trim();
        a.login = login.trim();
        about.put(name, a);
        Dirs.write(file, gson.toJson(about));
        host.settingsChanged();
    }

    private synchronized void delete(String name) throws IOException {
        keyring("delete", SECRET, name, null);
        about.remove(name);
        if (values != null) {
            values.remove(name);
        }
        Dirs.write(file, gson.toJson(about));
        host.settingsChanged();
    }

    private synchronized Map<String, String> values() throws IOException {
        if (values == null) {
            values = about.isEmpty() ? new HashMap<>() : load(SECRET);
        }
        return values;
    }

    @Override
    public synchronized void view(JsonObject settings) {
        JsonArray names = new JsonArray();
        about.keySet().forEach(names::add);
        settings.add("secrets", names);
    }

    // ------------------------------------------------------------------ for the agent

    @Override
    public void tools(ToolRegistry registry, Run run) {
        if (run.routine == null) {
            registry.add(new SecretsTool());
        }
    }

    @Override
    public boolean harmless(String tool) {
        return SecretsTool.NAME.equals(tool); // Shows names only, or asks the user itself.
    }

    @Override
    public SecretStore secrets(Run run) {
        synchronized (this) {
            // Read up front if that takes no question, so a value is hidden wherever it turns up.
            if (values == null && !about.isEmpty() && ready()) {
                try {
                    values();
                } catch (IOException e) {
                    System.err.println("secrets: " + e.getMessage());
                }
            }
        }
        return new SecretStore() {
            @Override
            public Map<String, String> list() {
                synchronized (Secrets.this) {
                    Map<String, String> notes = new TreeMap<>();
                    about.forEach((name, a) -> notes.put(name, a.note));
                    return notes;
                }
            }

            @Override
            public String get(String name) {
                synchronized (Secrets.this) {
                    // Only what was read already: this is also asked for every piece of output, to hide
                    // values in it, and one that was never read cannot be in there. `decide` reads them.
                    return values == null || !about.containsKey(name) ? null : values.get(name);
                }
            }

            @Override
            public String login(String name) {
                synchronized (Secrets.this) {
                    About a = about.get(name);
                    return a == null || a.login.isEmpty() ? null : a.login;
                }
            }

            @Override
            public boolean request(String name, String description, String reason, boolean withLogin) throws Exception {
                if (run.routine != null) {
                    return false;
                }
                JsonObject q = new JsonObject();
                q.addProperty("name", name);
                q.addProperty("description", description);
                q.addProperty("reason", reason.equals(description) ? "" : reason);
                q.addProperty("withLogin", withLogin);
                String old = login(name);
                q.addProperty("login", old == null ? "" : old);
                Optional<JsonElement> entered = run.askFor("secret", q);
                if (entered.isEmpty() || !entered.get().isJsonObject()) {
                    return false;
                }
                JsonObject given = entered.get().getAsJsonObject();
                String value = Args.string(given, "value");
                if (value.isEmpty()) {
                    return false;
                }
                save(name, value, description, withLogin ? Args.string(given, "login") : old == null ? "" : old);
                return true;
            }
        };
    }

    /** The saved secrets a call would be given; tools that pass placeholders on get none. */
    static List<String> used(ToolCall call) {
        return Set.of("agent", "subagents", SecretsTool.NAME).contains(call.name()) ? List.of()
                : com.termux.agent.core.tool.Secrets.used(call.arguments());
    }

    @Override
    public PermissionDecision decide(Run run, ToolCall call, JsonObject args) {
        List<String> names = used(call);
        if (names.isEmpty() || run.routine != null) { // Routines refuses them.
            return null;
        }
        synchronized (this) {
            if (!about.keySet().containsAll(names)) {
                return PermissionDecision.allow(); // The engine tells the model which one is missing.
            }
        }
        Set<String> yes = allowed.computeIfAbsent(run.conversation.id, id -> ConcurrentHashMap.newKeySet());
        if (!yes.containsAll(names)) {
            // A call that is handed a secret is shown to the user, whatever the mode.
            JsonObject q = new JsonObject();
            q.addProperty("use", call.name());
            q.add("args", args);
            q.add("names", gson.toJsonTree(names));
            Optional<JsonElement> answer = run.askFor("use-secret", q);
            if (answer.isEmpty()) {
                return PermissionDecision.deny("denied by user");
            }
            if (answer.get().isJsonPrimitive() && "session".equals(answer.get().getAsString())) {
                yes.addAll(names);
            }
        }
        try {
            if (!values().keySet().containsAll(names)) {
                List<String> gone = new ArrayList<>(names);
                gone.removeAll(values().keySet());
                return PermissionDecision.deny("the value of " + String.join(", ", gone)
                        + " is no longer in the system keyring. Ask the user for it again with the secrets tool");
            }
        } catch (IOException e) {
            return PermissionDecision.deny(e.getMessage());
        }
        return PermissionDecision.allow();
    }

    @Override
    public void removed(String conversationId) {
        allowed.remove(conversationId);
    }

    /**
     * Takes the values the engine put in front of a shell command out of it again, for the
     * command's environment: an argument list can be read by every user of the computer.
     */
    static String takeOut(String command, Map<String, String> environment) {
        for (Matcher m = EXPORT.matcher(command); m.find(); m = EXPORT.matcher(command)) {
            environment.put(m.group(1), m.group(2).replace("'\\''", "'"));
            command = command.substring(m.end());
        }
        return command;
    }
}
