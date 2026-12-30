package com.agentic.desktop;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Reading a tool's arguments, and describing them to the model. */
final class Args {

    private Args() {
    }

    static String string(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive() ? args.get(key).getAsString() : "";
    }

    static int integer(JsonObject args, String key, int fallback) {
        try {
            return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsInt() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    static JsonObject text(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", description);
        return o;
    }

    static JsonObject number(String description) {
        JsonObject o = text(description);
        o.addProperty("type", "integer");
        return o;
    }

    static JsonObject flag(String description) {
        JsonObject o = text(description);
        o.addProperty("type", "boolean");
        return o;
    }

    static JsonObject action(String... values) {
        JsonObject o = text("What to do.");
        JsonArray array = new JsonArray();
        for (String v : values) {
            array.add(v);
        }
        o.add("enum", array);
        return o;
    }

    static JsonObject params(JsonObject props) {
        JsonArray required = new JsonArray();
        required.add("action");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        params.add("properties", props);
        params.add("required", required);
        return params;
    }

    /** Whether the text has every word, whatever the case and the accents. */
    static boolean contains(String text, String[] words) {
        String folded = Store.fold(text);
        for (String word : words) {
            if (!folded.contains(word)) {
                return false;
            }
        }
        return true;
    }

    static String[] words(String query) {
        String q = Store.fold(query == null ? "" : query).trim();
        return q.isEmpty() ? new String[0] : q.split("\\s+");
    }
}
