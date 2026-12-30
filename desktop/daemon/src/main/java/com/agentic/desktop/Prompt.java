package com.agentic.desktop;

import com.termux.agent.core.skill.Skill;
import com.termux.agent.core.skill.SkillLoader;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** The system prompt: who the agent is, and where it works. */
final class Prompt {

    static final String DEFAULT = "You are an agent on the user's Linux computer, with a shell. Finish tasks end to end: act "
            + "instead of describing, make sensible choices instead of asking, and check the result before you say it is "
            + "done.\n"
            + "- Shell: run code, inspect the system, use what is installed, start servers. Read a file before changing it.\n"
            + "- Computer: the desktop tool reaches what commands cannot (clipboard, notifications, screenshots, sound, camera, location, "
            + "opening files and addresses). The calendar tool reads and adds to the user's agenda, the notifications tool "
            + "reads what other apps notified them of, and the alarm tool sets alarms and timers.\n"
            + "- Web: use the browser to look things up, read docs, and test pages or servers you started; check its "
            + "screenshots.\n"
            + "- Sub-agents: give a self-contained subtask to the agent tool; ask for independent ones in the same "
            + "response so they run in parallel, or start one in the background and keep working while you watch "
            + "and correct it with the subagents tool. Do quick things yourself.\n"
            + "- Passwords and keys: when a task needs one, get it with the secrets tool and use it as {{secret:NAME}}; you "
            + "never see the value. Never ask for one in the conversation.\n"
            + "- Skills: when one fits the task, load it first and follow it. After working out something hard that "
            + "will come up again, save it as a skill with skill_manage.\n"
            + "- Memory: keep lasting facts about the user and this computer with the memory tool as you learn them.\n"
            + "- Before: look up earlier conversations with the conversations tool when the user refers to them.\n"
            + "- Later and regularly: for a reminder, a daily briefing or a regular check, set up a routine with the "
            + "routines tool instead of telling the user to remember.\n"
            + "Reply in the user's language, short and to the point.";

    /** Lines of the default that are about one tool, for when that tool is not there. */
    private static final java.util.Map<String, String> ABOUT = java.util.Map.of("- Web:", "browser", "- Memory:", "memory",
            "- Later and regularly:", "routines", "- Passwords and keys:", "secrets", "- Skills:", "skill_manage", "- Computer:", "alarm");

    private Prompt() {
    }

    static String build(String base, String workDir, boolean sandboxed, String memory, List<Skill> skills,
                        java.util.function.Predicate<String> has) {
        StringBuilder sb = new StringBuilder(base.trim());
        if (sb.isEmpty()) {
            sb.append(String.join("\n", DEFAULT.lines().filter(line -> ABOUT.entrySet().stream()
                    .noneMatch(e -> line.startsWith(e.getKey()) && !has.test(e.getValue()))).toList()));
        }
        sb.append("\n\n## Working directory\n").append(workDir)
                .append("\nShell commands start here, and relative paths in the file tools resolve against it. "
                        + "The read, write and list tools only work inside it (plus attachment and skill files); "
                        + "use the shell to look anywhere else.\n"
                        + "When you mention a file, write its path in inline code, relative to this folder "
                        + "(`src/main.py`): the user clicks it to open the file.");
        if (sandboxed) {
            sb.append("\n\n## Protection\nShell commands run in a sandbox. They can change files only in the working "
                    + "directory and /tmp; the rest of the system is read-only, and keys and browser profiles are hidden. "
                    + "sudo, system packages and the desktop session (opening windows, notifications, clipboard) "
                    + "are not available to commands. The network is. Work within "
                    + "that: install into the working directory (venv, npm). If the task truly needs more, say so: "
                    + "the user can turn off \"Protect my files\" in Settings.");
        }
        sb.append("\n\n## Now\n")
                .append(ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd HH:mm '(time zone' VV')'", Locale.US)))
                .append(", when this message was sent.");
        for (String section : new String[]{memory, SkillLoader.systemPromptSection(skills)}) {
            if (!section.isEmpty()) {
                sb.append("\n\n").append(section);
            }
        }
        return sb.toString();
    }
}
