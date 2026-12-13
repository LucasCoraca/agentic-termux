package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lets the agent use a secret without seeing it. The model writes {@code {{secret:NAME}}} in a
 * tool's arguments; the value is put in when the tool runs, and taken out again of everything the
 * tool returns.
 *
 * <p>This keeps a value out of the conversation in ordinary use. It is not a wall against a model
 * that sets out to reveal one: a command can transform a value (reverse it, encode it) so that it
 * is no longer recognised in the output.
 */
public final class Secrets {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*secret:\\s*([A-Za-z0-9_.-]+)\\s*\\}\\}");
    /** Shorter values are not hidden in results: they would match unrelated text all the time. */
    static final int MIN_REDACTED_LENGTH = 4;
    private static final String ENV_PREFIX = "AGENT_SECRET_";

    private Secrets() {
    }

    public static String placeholder(String name) {
        return "{{secret:" + name + "}}";
    }

    /** Names are upper case letters, digits and underscores; null if nothing is left. */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String name = raw.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_").replaceAll("^_+|_+$", "");
        return name.isEmpty() ? null : name;
    }

    /** The secrets a tool call's arguments (as JSON text) ask for. */
    public static List<String> used(String arguments) {
        Set<String> names = new LinkedHashSet<>();
        if (arguments != null) {
            Matcher m = PLACEHOLDER.matcher(arguments);
            while (m.find()) {
                String name = normalize(m.group(1));
                if (name != null) {
                    names.add(name);
                }
            }
        }
        return new ArrayList<>(names);
    }

    /** A copy of the arguments with every placeholder replaced by its value. */
    public static JsonObject resolve(JsonObject args, SecretStore store) {
        return fill(args, store).getAsJsonObject();
    }

    private static JsonElement fill(JsonElement element, SecretStore store) {
        if (element == null || element.isJsonNull()) {
            return element;
        }
        if (element.isJsonObject()) {
            JsonObject copy = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                copy.add(entry.getKey(), fill(entry.getValue(), store));
            }
            return copy;
        }
        if (element.isJsonArray()) {
            JsonArray copy = new JsonArray();
            for (JsonElement item : element.getAsJsonArray()) {
                copy.add(fill(item, store));
            }
            return copy;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        return primitive.isString() ? new JsonPrimitive(fill(primitive.getAsString(), store)) : primitive;
    }

    private static String fill(String text, SecretStore store) {
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(value(m.group(1), store)));
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * A shell command with its placeholders replaced by environment variables, which are set in
     * front of it. The value is then never parsed as shell text, whatever characters it has, as
     * long as the command has the placeholder in double quotes or unquoted.
     */
    public static String resolveShell(String command, SecretStore store) {
        Matcher m = PLACEHOLDER.matcher(command);
        StringBuffer out = new StringBuffer();
        StringBuilder exports = new StringBuilder();
        Set<String> seen = new LinkedHashSet<>();
        while (m.find()) {
            String name = normalize(m.group(1));
            String value = value(m.group(1), store);
            if (seen.add(name)) {
                exports.append("export ").append(ENV_PREFIX).append(name).append("='")
                        .append(value.replace("'", "'\\''")).append("'\n");
            }
            m.appendReplacement(out, Matcher.quoteReplacement("${" + ENV_PREFIX + name + "}"));
        }
        m.appendTail(out);
        return exports + out.toString();
    }

    private static String value(String rawName, SecretStore store) {
        String name = normalize(rawName);
        String value = name == null ? null : store.get(name);
        if (value == null) {
            throw new IllegalArgumentException("there is no saved secret named " + (name == null ? rawName : name)
                    + ". Ask the user for it with the secrets tool (action \"request\"), then try again.");
        }
        return value;
    }

    /** The text with every saved value replaced by its placeholder. */
    public static String redact(String text, SecretStore store) {
        if (text == null || text.isEmpty() || store == null) {
            return text;
        }
        Map<String, String> names;
        try {
            names = store.list();
        } catch (RuntimeException e) {
            return text;
        }
        List<String[]> values = new ArrayList<>();
        for (String name : names.keySet()) {
            String value = store.get(name);
            if (value != null && value.length() >= MIN_REDACTED_LENGTH) {
                values.add(new String[] {name, value});
            }
        }
        // Longest first, so a value that contains another is hidden whole.
        values.sort((a, b) -> b[1].length() - a[1].length());
        for (String[] v : values) {
            if (text.contains(v[1])) {
                text = text.replace(v[1], placeholder(v[0]));
            }
        }
        return text;
    }
}
