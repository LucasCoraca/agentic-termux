package com.termux.agent.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Notices when the model is stuck repeating tool calls without making progress, so it can be
 * told about it instead of burning steps until the step limit.
 *
 * <p>Each executed call is recorded as an outcome: the tool name, its canonical arguments and a
 * hash of what it returned. A loop is the end of the history repeating one cycle of 1 to
 * {@value #MAX_CYCLE} outcomes {@code repeats} times in a row: the same call three times, or
 * A, B, A, B, A, B. Comparing results as well as calls (like OpenHands' stuck detector) keeps
 * polling from being flagged while its output still changes, and requiring an unbroken cycle
 * (like Gemini CLI) keeps a command that is run now and then during real work from being
 * flagged.
 *
 * <p>Escalation: when a loop forms, a warning is appended to the tool result that completed it
 * ({@link #record}). If the model still makes the call the cycle predicts next, the call is not
 * executed ({@link Verdict#BLOCK}), and after {@value #MAX_BLOCKS} blocked calls without
 * progress in between the run is stopped ({@link Verdict#STOP}).
 */
public final class LoopDetector {

    public enum Verdict { OK, BLOCK, STOP }

    static final int MAX_CYCLE = 4;
    static final int MAX_BLOCKS = 3;

    private final int repeats;
    private final List<Entry> history = new ArrayList<>();
    private int blocked;

    /** @param repeats how many times a cycle must repeat to count as a loop (at least 2). */
    public LoopDetector(int repeats) {
        this.repeats = Math.max(2, repeats);
    }

    /** Identifies a call by tool name and arguments, ignoring key order and whitespace. */
    public static String key(String name, String arguments) {
        String args;
        try {
            args = canonical(JsonParser.parseString(arguments)).toString();
        } catch (RuntimeException e) {
            args = arguments == null ? "" : arguments.trim();
        }
        return name + ":" + args;
    }

    /** Call before executing; says whether the call is the next step of a loop already warned about. */
    public Verdict check(String key) {
        int cycle = cycleLength();
        if (cycle == 0 || !history.get(history.size() - cycle).key.equals(key)) {
            return Verdict.OK;
        }
        blocked++;
        return blocked >= MAX_BLOCKS ? Verdict.STOP : Verdict.BLOCK;
    }

    /** Records an executed call; returns a warning to append to its result, or null. */
    public String record(String key, String tool, String result) {
        history.add(new Entry(key, tool, key + "\n" + sha256(result == null ? "" : result)));
        int max = MAX_CYCLE * repeats + 1;
        if (history.size() > max) {
            history.subList(0, history.size() - max).clear();
        }
        int cycle = cycleLength();
        if (cycle == 0) {
            blocked = 0; // Progress: a new outcome broke any loop.
            return null;
        }
        return warning(cycle);
    }

    /** Forgets the history: new instructions arrived, so earlier repeats no longer count. */
    public void reset() {
        history.clear();
        blocked = 0;
    }

    /** Text returned to the model instead of running a blocked call. */
    public String blockedMessage() {
        return "Not executed: [Loop detected] this call is the next step of a loop you were already warned about; "
                + "it already returned the same result " + repeats + " times in a row (see the earlier results), "
                + "so running it again would not change anything. Do not repeat it. Try a different approach, "
                + "or stop calling tools and explain to the user what is blocking you.";
    }

    /** Length of the cycle that the end of the history repeats, or 0 if there is none. */
    private int cycleLength() {
        int size = history.size();
        for (int k = 1; k <= MAX_CYCLE; k++) {
            int n = k * repeats;
            if (size < n) {
                break;
            }
            boolean repeating = true;
            for (int i = size - n; i < size - k && repeating; i++) {
                repeating = history.get(i).outcome.equals(history.get(i + k).outcome);
            }
            if (repeating) {
                return k;
            }
        }
        return 0;
    }

    private String warning(int cycle) {
        StringBuilder what = new StringBuilder();
        if (cycle == 1) {
            what.append("you have now called `").append(history.get(history.size() - 1).tool)
                    .append("` with the same arguments ").append(repeats)
                    .append(" times in a row and got the same result every time.");
        } else {
            what.append("your last ").append(cycle * repeats).append(" tool calls repeat the same cycle of ")
                    .append(cycle).append(" calls (");
            for (int i = history.size() - cycle; i < history.size(); i++) {
                what.append(i > history.size() - cycle ? " → " : "").append('`').append(history.get(i).tool).append('`');
            }
            what.append(") ").append(repeats).append(" times, with the same results every time.");
        }
        return "\n\n[Loop detected] You appear to be stuck in a loop: " + what
                + " Repeating it will not give a different result. Stop and reconsider: read the results above for "
                + "why this is not working, then try a different approach. If you are waiting for something to change, "
                + "wait longer between checks. If you cannot make progress, explain the problem to the user instead of "
                + "calling more tools. The next repeat of this call will not be executed.";
    }

    private static JsonElement canonical(JsonElement element) {
        if (element.isJsonObject()) {
            Map<String, JsonElement> sorted = new TreeMap<>();
            for (Map.Entry<String, JsonElement> e : element.getAsJsonObject().entrySet()) {
                sorted.put(e.getKey(), canonical(e.getValue()));
            }
            JsonObject out = new JsonObject();
            for (Map.Entry<String, JsonElement> e : sorted.entrySet()) {
                out.add(e.getKey(), e.getValue());
            }
            return out;
        }
        if (element.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement e : element.getAsJsonArray()) {
                out.add(canonical(e));
            }
            return out;
        }
        return element;
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 12; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode()) + ":" + text.length();
        }
    }

    private static final class Entry {
        final String key;
        final String tool;
        final String outcome;

        Entry(String key, String tool, String outcome) {
            this.key = key;
            this.tool = tool;
            this.outcome = outcome;
        }
    }
}
