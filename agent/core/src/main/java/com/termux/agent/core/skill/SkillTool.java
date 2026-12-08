package com.termux.agent.core.skill;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.util.List;

/** Loads a skill's instructions on demand (progressive disclosure). */
public final class SkillTool implements Tool {

    public static final String NAME = "skill";

    private final List<Skill> skills;
    private final ToolSpec spec;

    public SkillTool(List<Skill> skills) {
        this.skills = skills;
        JsonObject name = new JsonObject();
        name.addProperty("type", "string");
        name.addProperty("description", "Name of the skill to load, exactly as listed in the system prompt.");
        if (skills.size() <= 200) {
            JsonArray names = new JsonArray();
            for (Skill s : skills) {
                names.add(s.name);
            }
            name.add("enum", names);
        }
        JsonObject props = new JsonObject();
        props.add("name", name);
        JsonArray required = new JsonArray();
        required.add("name");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        params.add("properties", props);
        params.add("required", required);
        spec = new ToolSpec(NAME,
                "Load a skill's full instructions. Call this before working on a task that matches one of the "
                        + "skills listed in the system prompt.", params);
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String wanted = args != null && args.has("name") ? args.get("name").getAsString().trim() : "";
        for (Skill s : skills) {
            if (s.name.equalsIgnoreCase(wanted)) {
                return s.render();
            }
        }
        StringBuilder sb = new StringBuilder("Error: no skill named \"").append(wanted).append("\". Available: ");
        for (int i = 0; i < skills.size(); i++) {
            sb.append(i == 0 ? "" : ", ").append(skills.get(i).name);
        }
        return sb.toString();
    }
}
