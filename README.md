# Agentic Termux

A fork of [Termux](https://github.com/termux/termux-app) with a built-in AI agent. Open the **Agent** screen, describe what you want, and the agent runs shell commands, reads and writes files, and calls Termux:API on your phone to get it done. It streams its reasoning and every tool call so you can watch, and it asks before running anything unless you allow it not to.

The agent talks to any **OpenAI-compatible API**: a llama.cpp / llama-swap / Ollama server on your own network, or a hosted provider (OpenRouter, OpenAI, Gemini, Groq, DeepSeek, Mistral, OpenCode Zen…). Nothing leaves the phone except requests to the server you configure.

**On a Linux computer** the same agent runs as a native GTK app: see [desktop/](desktop/README.md). Both use the engine in `agent/core` and the plugins in `plugins/`.

<p>
  <img src="docs/screenshots/chat.png" width="24%" alt="Agent answering with a table after running shell commands">
  <img src="docs/screenshots/tools.png" width="24%" alt="Thinking and shell tool calls">
  <img src="docs/screenshots/approval.png" width="24%" alt="Permission prompt before running a shell command">
  <img src="docs/screenshots/vision.png" width="24%" alt="Model reading an attached screenshot of Termux errors">
</p>

## Features

**Agent**
- Tools: `shell` (live output streamed into the chat), `read` (also Word, Excel and PowerPoint files, as Markdown: text, tables, sheets with formulas, slides with speaker notes), `write`, `list`, `termux_api` (battery, notifications, camera, location… needs the [Termux:API](https://github.com/termux/termux-api) app), and `skill`.
- **Ask** mode asks before each tool call (*Deny / Allow once / Always allow*). **Free** mode (the lock button) runs tools without asking. The mode is per conversation.
- **Working directory per conversation.** Starting a new conversation opens a folder picker (Home, shared storage, any path, or a new folder); change it later from the ⋮ menu. Shell commands start there, and `read` / `write` / `list` stay inside it (plus attachments and skills). Defaults to the last folder used, else `~`.
- **Loop detection**: when the agent repeats the same tool calls with the same results (one call, or a cycle like A → B → A → B), it's told it is in a loop and asked to change approach; if it keeps going, the calls are blocked and then the run is stopped.
- **Sub-agents**: the agent can hand a self-contained task to a sub-agent with a fresh context and get back only its report; several asked for together run in parallel, each with its own browser. It can also start one in the background and keep working: the `subagents` tool lets it see what a sub-agent is doing, send it new instructions, wait for it or stop it, and the report arrives by itself when it finishes. You can do the same from a running sub-agent's card (*Send it a message*, *Stop it*). A sub-agent that gets stuck repeating the same calls is warned, then stopped, and the main agent is told why.
- **Rich UI replies** in [OpenUI Lang](https://www.openui.com/docs/openui-lang/overview): the agent can answer with cards, stat tiles, tables, tabs, bar / line / donut charts and forms, rendered natively as they stream. Buttons and forms send their values back to the agent. Turn it off in Settings → Behavior.
- **File browser**: the folder button in the header browses the conversation's working folder and previews files: text and code with line numbers, Markdown, images, PDFs, and Word, Excel and PowerPoint files (.docx, .xlsx, .pptx) (HTML opens in the agent's browser; anything else opens in another app). File paths in the agent's replies (`src/main.py`, `src/main.py:42`) are tappable and open the file at that line. Long-press a file to add its path to your message.
- **Browser for the agent**: a `browser` tool to open pages (including `http://localhost` servers it starts and `file://` pages), read them as text with numbered elements (including Shadow DOM and same-site iframes), click, type, scroll, upload files, run JavaScript and take screenshots (for vision models). It reads the console of each page, with logged objects in full, plus failed requests with their status codes. Downloads are saved in `~/Downloads`, and self-signed certificates are accepted for localhost only. It can resize the window (phone, tablet, desktop or any size, with a desktop user agent for desktop) to test responsive layouts. Watch it full screen or in a floating window inside the app, and switch or close it from the globe button in the header; it keeps working while the app is in the background. Turn it off in Settings → Behavior.
- **Conversation search** in the drawer: matches titles and message text (case- and accent-insensitive) and shows the matching snippet.
- **Plugins** (⋮ → Plugins): install connectors and tools from plugin repositories, with an icon, description and Install / Settings / Update / Remove buttons for each. A plugin installs Termux packages, asks for its settings (tokens are kept in the app's private storage), and gives the agent tools, MCP servers, skills and instructions. The default repository has 3D Designs, GitHub, Slack, push notifications (ntfy) and Node.js; anyone can publish their own. See [plugins/README.md](plugins/README.md) to write one.
- **3D Designs** (a plugin): describe a bracket, a hinge or a holder and the agent designs it as real solids you can turn, move, stress test and print. The design opens inside the app, under the chat's **Open 3D designs** button or from ⋮; tap a face to comment on it. The tools lead the model through 19 steps, from what the part must do to the final review, and refuse what comes too early, so smaller models manage too. Stress tests are estimates, not proof.
- **Claude Code as a provider** (experimental; Settings → Providers → Add → Claude Code): the agent runs on [Claude Code](https://claude.com/claude-code) in Termux instead of calling a model API. The app installs Claude Code as published, unmodified, and opens Claude Code's own sign-in in a terminal: you sign in there with your own Claude account, and the app never reads or stores that sign-in. Claude Code keeps its own tools and also gets the app's (memory, calendar, notifications, alarms, routines, secrets, skills, the browser), with the usual Allow dialog. Whether your Claude plan permits this use is between you and Anthropic's terms.
- **MCP servers** from `~/.agent/mcp.json`, in the Claude Desktop `{"mcpServers": {...}}` format (local commands over stdio, or remote servers over HTTP / SSE).
- **Skills** from `~/.agent/skills/<name>/SKILL.md`; `~/.claude/skills` is read too.
- Runs in a foreground service, so a reply keeps going when you switch apps.

**Chat**
- Markdown with tables and code blocks. Collapsible *Thought* sections and expandable tool cards.
- **Image attachments** from the gallery, the camera or files, for models with vision. Vision support is detected automatically and can be overridden.
- Edit and resend any earlier message (rolls the conversation back), retry on errors, and see live tokens per second.
- **Several conversations at once**: start a task, open or create another conversation and start one there too. Each keeps working in the background; the conversation list shows which are *Working…* or *Need permission*, and when you come back to one it shows everything it did meanwhile.
- **Talk to the agent while it works**: type in the message box during a run and send. The agent reads it before its next step, so you can correct or add to the task without stopping it. With the box empty the button stops the run.
- **Memory**: the agent keeps short notes between conversations, about you (name, preferences, corrections you gave it) and about the phone (what works here and what does not). It writes them itself as it learns things and reads them at the start of every conversation. **Settings → Assistant → Memory** shows every note and lets you edit, add or remove them, or switch memory off. The notes are small on purpose (1,400 and 2,200 characters): when they are full the agent has to merge or drop some.
- **Earlier conversations**: the agent can search what was said before and read it back, so "like last time" works.
- **Routines**: things the agent does on a schedule without being asked: a reminder ("remind me in 2 hours to call the bank"), a morning briefing, a regular check. Ask for one in a conversation (you approve each one, whatever the permission mode) or add it under **Settings → Assistant → Routines**. Schedules are plain text: `in 30m`, `tomorrow at 9am`, `daily at 7am`, `weekdays at 8:30`, `every monday at 9am`, `every 2h`, or a cron line. Each run is a new conversation, and its result arrives as a notification; a run with nothing worth telling stays silent. Nobody is there to approve tools, so a routine can only read files, use the browser, its skills and its memory; it cannot run commands, write files or use saved secrets. You can allow one routine every tool (secrets stay unavailable). A routine that fails three times in a row is paused. Android may delay routines unless the app is allowed to run in the background; the Routines screen offers that setting.
- **Calendar, notifications and alarms**: with your permission the agent reads the phone's calendar and adds events (`calendar`), reads what other apps notified you of (`notifications`: messages, mail, deliveries, bank alerts) and sets alarms and timers in the clock app (`alarm`). Calendar access is an ordinary Android permission, asked for the first time the agent needs it; reading notifications is turned on under **Settings → Phone access**, which opens Android's "notification access" screen. A routine can read the calendar and notifications (so a morning briefing can include your day and what came in) but cannot add events or set alarms. Notification text comes from other people, and the agent is told to report it, not obey it; this is a real risk with any model, so think before giving a routine that reads notifications every tool.
- **Android Auto and answering from notifications**: what the agent says arrives as a conversation notification you can answer, from the phone's notification shade, a watch, or by voice in a car with Android Auto, which reads the message aloud. Your answer is your next message in that conversation, and the agent is told to answer in short spoken sentences while you drive. When the phone connects to a car the agent posts "I am here. Reply to ask me something." so there is something to answer (switch off under **Settings → Android Auto**). Because the app is not from Google Play, Android Auto only shows it after you turn on **Unknown sources** in Android Auto's developer settings (tap Version ten times in Android Auto's settings). Nothing can be approved from the car, so in a conversation that asks before running tools, the agent waits for you.
- **Skills it writes itself**: after working out something that will come up again, the agent can save it as a skill and correct it later, in `~/.agent/skills`.
- **Secrets**: when a task needs a password, token or key, the agent asks for it and you type it into a masked prompt (for an account, together with its login name, which the agent is told). It is saved encrypted on the device (Android Keystore) with a description of what it is for, so in later conversations the agent finds it by searching instead of asking again. The agent uses it by name, as `{{secret:NAME}}` in a shell command, a browser form or a file. The value is filled in when the tool runs and hidden again in what comes back, so the model never sees it. Each use is shown to you first, whatever the permission mode, and takes your fingerprint (or face, or the screen lock) to allow. *Allow for this session* lets that conversation keep using that secret without asking again until the app is closed. **Settings → Secrets** lists them and lets you add one, change its description, login name or value, or delete it. This keeps secrets out of the conversation in normal use; it does not stop a model that deliberately disguises a value (for example by encoding it) before printing it.
- Multiple saved conversations. History, including tool calls, is restored after the app restarts.
- A context-window ring, `/compact`, and automatic compaction when the context fills up.
- **Reasoning effort** per provider: *Default / Off / Low / Medium / High*. Tap the model name in the chat header to change it, along with the model. It's sent as `reasoning_effort`, and local llama.cpp servers also get `chat_template_kwargs.enable_thinking`.
- **Voice**: on-device Whisper dictation with silero VAD, and Kokoro read-aloud, via sherpa-onnx. Models download on first use.

**Android**
- **Notifications** when a reply finishes, or when the agent needs permission, while you're in another app. Tapping one opens that conversation.
- A second launcher icon, **Agent**, that opens straight into the agent as its own task, next to the normal Termux icon.
- **Foldables and tablets**: on wide screens the conversation list stays open as a side pane.

<p>
  <img src="docs/screenshots/wide_vision.png" width="49%" alt="Wide layout with conversation side pane">
  <img src="docs/screenshots/wide_chat.png" width="49%" alt="Wide layout showing a table answer">
</p>

<p>
  <img src="docs/screenshots/attach.png" width="24%" alt="Composer with an image attached">
  <img src="docs/screenshots/effort.png" width="24%" alt="Reasoning effort dialog">
  <img src="docs/screenshots/settings.png" width="24%" alt="Agent settings">
  <img src="docs/screenshots/launcher.png" width="24%" alt="Termux and Agent launcher icons">
</p>

<p>
  <img src="docs/screenshots/notify_reply.png" width="49%" alt="Response ready notification">
  <img src="docs/screenshots/notify_permission.png" width="49%" alt="Agent needs permission notification">
</p>

## Getting started

1. Install the APK. Download it from the [Actions](../../actions) artifacts or build it yourself (see below). It replaces an existing Termux install from F-Droid/GitHub only if it's signed with the same key, so uninstall that first or use a separate device or profile.
2. Open **Agent** (or long-press the Termux terminal → **More… → Agent**), then **⋮ → Settings → Add provider**.
3. Pick a preset, or enter a base URL, an API key and a model. The model list is fetched from the server.

### Using a server on your computer

Any OpenAI-compatible server works. For llama.cpp:

```sh
llama-server -m model.gguf --host 0.0.0.0 --port 8080 --jinja
```

Then set the base URL to `http://<your-computer-ip>:8080/v1`. The default, `http://127.0.0.1:8080/v1`, also works if you forward the port over USB with `adb reverse tcp:8080 tcp:8080`, or if you run the server inside Termux itself.

The model needs to support **tool calling** (for llama.cpp, use `--jinja` with a model whose chat template supports tools). For image attachments it also needs vision support (an `--mmproj` file).

### MCP and skills

```jsonc
// ~/.agent/mcp.json
{
  "mcpServers": {
    "fetch": { "command": "uvx", "args": ["mcp-server-fetch"] },
    "remote": { "type": "http", "url": "https://example.com/mcp", "headers": { "Authorization": "Bearer …" } }
  }
}
```

A skill is a folder with a `SKILL.md` (with `name` and `description` frontmatter) in `~/.agent/skills/`. The agent sees the list of skills and loads one when it's relevant.

## Building

Requirements: JDK 17, an Android SDK with platform 36, build-tools 35/36, and NDK 29.0.14206865.

```sh
export TERMUX_SPLIT_APKS_FOR_DEBUG_BUILDS=0
./gradlew :core:test assembleDebug
# → app/build/outputs/apk/debug/termux-app_*_universal.apk
```

The agent logic (engine, OpenAI client, tools, MCP, compaction) is a plain Java library in [`agent/core`](agent/core) with its own unit tests. You can run it on a desktop against a server:

```sh
AGENT_BASE_URL=http://127.0.0.1:8080/v1 AGENT_MODEL=my-model \
  ./gradlew :core:runCli -PagentArgs="List the files here"
```

The Android side lives in `app/src/main/java/com/termux/app/Agent*.java` and `app/.../activities/Agent*.java`. CI builds a debug APK on every push ([workflow](.github/workflows/build-debug-apk.yml)).

## Credits and license

Based on [Termux](https://github.com/termux/termux-app) by the Termux developers, released under **GPLv3 only**, like this fork. See [LICENSE.md](LICENSE.md). The original Termux README, with installation, plugin and contribution notes, is at [docs/TERMUX_README.md](docs/TERMUX_README.md).

Speech uses [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) and [piper-phonemize](https://github.com/rhasspy/piper-phonemize); their notices are in [`app/src/main/assets/licenses/TTS-NOTICE.txt`](app/src/main/assets/licenses/TTS-NOTICE.txt). Fonts: Inter and OpenMono (OFL).

This is an independent project, not affiliated with or endorsed by the Termux project.
