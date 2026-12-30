package com.agentic.desktop;

import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Predicate;

/** The desktop itself, which commands in the sandbox cannot reach: clipboard, volume, screenshots… */
final class DesktopTool implements Tool {

    static final String NAME = "desktop";

    private static final String[] ACTIONS = {"clipboard_get", "clipboard_set", "notify", "open", "screenshot", "battery",
            "volume", "brightness", "media", "photo", "location"};
    private static final String DESCRIPTION = "Use the user's desktop. Actions: \"clipboard_get\"; \"clipboard_set\" (text);"
            + " \"notify\" shows a notification (title, text); \"open\" opens a file or address in the user's usual program"
            + " (target); \"screenshot\" takes a picture of the screen and saves it in the working directory, where the read"
            + " tool can look at it; \"battery\"; \"volume\" and \"brightness\" tell the level, or set it (value, 0 to 100;"
            + " mute, true or false, for volume); \"media\" controls the music or video that is playing (command: status,"
            + " play, pause, play_pause, next, previous or stop); \"photo\" takes a picture with the camera and saves it in the working directory;"
            + " \"location\" tells roughly where the computer is.";

    private final String workDir;
    private final ToolSpec spec;
    private final Predicate<String> allowed;

    DesktopTool(String workDir, Predicate<String> allowed) {
        this.allowed = allowed;
        this.workDir = workDir;
        JsonObject props = new JsonObject();
        props.add("action", Args.action(ACTIONS));
        props.add("text", Args.text("What to copy (clipboard_set) or say (notify)."));
        props.add("title", Args.text("The notification's title (notify)."));
        props.add("target", Args.text("A file or an address such as https://… (open)."));
        props.add("value", Args.number("The level in percent, 0 to 100 (volume, brightness)."));
        props.add("mute", Args.flag("Turn the sound off or on (volume)."));
        props.add("command", Args.text("What to do with the player (media)."));
        spec = new ToolSpec(NAME, DESCRIPTION, Args.params(props));
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) {
        String action = Args.string(args, "action");
        if (!List.of(ACTIONS).contains(action)) {
            return "Error: action must be one of " + String.join(", ", ACTIONS) + ".";
        }
        JsonObject request = args.deepCopy();
        request.addProperty("folder", workDir);
        if (action.equals("clipboard_set") && !args.has("text")) {
            return "Error: give the text to copy.";
        }
        if (action.equals("open") && Args.string(args, "target").isBlank()) {
            return "Error: give the file or address to open.";
        }
        String access = action.equals("photo") ? "camera" : action.equals("location") ? "location" : null;
        if (access != null && !allowed.test(access)) {
            return "Error: you are not allowed to use the " + access + ". The user can allow it in Settings, under Computer access.";
        }
        boolean photo = action.equals("photo");
        request.addProperty("save", Path.of(workDir, (photo ? "photo-" : "screenshot-")
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + (photo ? ".jpg" : ".png")).toString());
        try {
            return Helper.call("desktop.py", request, 75).get("text").getAsString();
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }
}
