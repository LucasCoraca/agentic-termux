package com.termux.agent.core.skill;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Lets the agent write down how it did something, as a skill it can load next time. */
public final class SkillManageTool implements Tool {

    public static final String NAME = "skill_manage";

    private static final String DESCRIPTION = "Write, improve or delete your own skills: instructions you load again"
            + " when a similar task comes back. Save a skill after you worked out how to do something that took"
            + " several steps, dead ends or a correction from the user, and that is likely to be needed again; fix"
            + " the skill when you find it wrong or incomplete while using it. Do not save one-off tasks. Actions:"
            + " \"create\" (name: lower-case words joined by dashes, e.g. \"renew-car-insurance\"; description: one"
            + " or two sentences saying when to use it, which is all you see before loading it; content: the"
            + " instructions in markdown, with the exact commands, addresses and pitfalls), \"patch\" (name,"
            + " old_text: text that appears once in the skill; new_text: what replaces it) and \"delete\" (name)."
            + " Never put passwords or keys in a skill: refer to them as {{secret:NAME}}. A new skill is listed"
            + " from the next message on.";

    private final File root;
    private final ToolSpec spec = new ToolSpec(NAME, DESCRIPTION, parameters());

    /** @param root the folder skills are written to, one folder per skill */
    public SkillManageTool(File root) {
        this.root = root;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String action = string(args, "action");
        String name = string(args, "name").trim().toLowerCase(java.util.Locale.ROOT);
        if (!name.matches("[a-z0-9][a-z0-9-]{0,62}[a-z0-9]")) {
            return "Error: name must be lower-case letters, digits and dashes, e.g. \"renew-car-insurance\".";
        }
        File dir = new File(root, name);
        File file = new File(dir, "SKILL.md");
        if ("create".equals(action)) {
            String description = string(args, "description").trim().replaceAll("\\s+", " ");
            String content = string(args, "content").trim();
            if (description.isEmpty() || content.isEmpty()) {
                return "Error: a skill needs a description (when to use it) and content (the instructions).";
            }
            if (description.length() > 400) {
                return "Error: the description is too long (400 characters at most); details go in the content.";
            }
            if (file.exists()) {
                return "Error: a skill named \"" + name + "\" already exists. Change it with action \"patch\", or delete it first.";
            }
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("could not create " + dir);
            }
            write(file, "---\nname: " + name + "\ndescription: \"" + description.replace("\\", "\\\\").replace("\"", "\\\"")
                    + "\"\n---\n\n" + SkillLoader.stripFrontmatter(content).trim() + "\n");
            return "Saved the skill \"" + name + "\" (" + file.getAbsolutePath() + "). It is listed from the next message on.";
        }
        if (!file.isFile()) {
            return "Error: you have no skill named \"" + name + "\" in " + root.getAbsolutePath()
                    + " (skills that came with a plugin or that the user wrote elsewhere cannot be changed here).";
        }
        if ("patch".equals(action)) {
            String oldText = string(args, "old_text");
            String newText = string(args, "new_text");
            if (oldText.isEmpty()) {
                return "Error: old_text is needed: the text to replace, exactly as it is in the skill.";
            }
            String text = SkillLoader.read(file);
            int at = text.indexOf(oldText);
            if (at < 0) {
                return "Error: the skill does not contain that old_text. Load it with the skill tool and copy the text exactly.";
            }
            if (text.indexOf(oldText, at + 1) >= 0) {
                return "Error: old_text appears more than once in the skill. Include more of the surrounding text.";
            }
            write(file, text.substring(0, at) + newText + text.substring(at + oldText.length()));
            return "Updated the skill \"" + name + "\".";
        }
        if ("delete".equals(action)) {
            deleteRecursively(dir);
            return "Deleted the skill \"" + name + "\".";
        }
        return "Error: action must be \"create\", \"patch\" or \"delete\".";
    }

    private static void write(File file, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        f.delete();
    }

    private static String string(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : "";
    }

    private static JsonObject parameters() {
        JsonObject props = new JsonObject();
        JsonObject action = text("What to do.");
        JsonArray actions = new JsonArray();
        actions.add("create");
        actions.add("patch");
        actions.add("delete");
        action.add("enum", actions);
        props.add("action", action);
        props.add("name", text("The skill's name: lower-case words joined by dashes."));
        props.add("description", text("When to use the skill, in one or two sentences (create)."));
        props.add("content", text("The instructions, in markdown (create)."));
        props.add("old_text", text("Text that appears once in the skill (patch)."));
        props.add("new_text", text("What replaces old_text (patch)."));
        JsonArray required = new JsonArray();
        required.add("action");
        required.add("name");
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
