# Agent for the Linux desktop

The agent of [Agentic Termux](../README.md), with the same look, as a native GTK app. It works with any OpenAI-compatible server: llama.cpp or Ollama on this computer, OpenRouter, OpenAI, Groq…

    sudo apt install openjdk-17-jdk python3-gi gir1.2-adw-1 python3-markdown-it bubblewrap \
        gir1.2-webkit-6.0 gir1.2-secret-1 poppler-utils
    cd desktop
    ./build.sh
    bin/agentic-desktop      # or ./install.sh, to have it in the applications menu

## What it does

- **Rich answers (OpenUI):** cards, tables, charts, tabs and forms, drawn as native widgets while the answer arrives.
  Buttons and forms send their values back to the agent.
- **Browser:** the agent can open, read, click and screenshot web pages, including servers it starts. Watch or use it
  with the globe button, in the side panel or a floating view.
- **Files:** the folder button (Ctrl+E) browses the working folder and previews code, Markdown, images, PDF and Office
  files. File paths in replies open there, at the right line.
- **Voice:** click the microphone to dictate, or the speaker under a reply to hear it. Both run on this computer. The first
  use asks before downloading (dictation about 181 MB, voice about 370 MB) into `~/.local/share/agentic-desktop/voice`.
  Japanese kanji are not read correctly.
- **Assistant:** memory, earlier conversations, routines, alarms, calendar, notifications, clipboard, screenshots, camera
  and location. Calendar, camera and location are asked for at first use.
- **Passwords and keys** the agent uses by name and never sees; each use is confirmed with your computer's password or
  fingerprint.
- **Plugins, MCP servers and skills**, from Settings. Plugins that need packages install them with `apt`, after asking for
  your password.
- **Claude Code as a provider** (experimental): Settings → Add provider → Claude Code. Your own Claude Code answers, signed
  in with your own Claude account; the app installs it if it is missing and never reads the sign-in. It keeps its own tools,
  gets the app's as well, and asks in the usual dialog. Its settings and sign-in for this app are in
  `~/.local/share/agentic-desktop/claude-code`, apart from the `~/.claude` of your terminal. Whether your Claude plan
  permits this use is between you and Anthropic's terms.
- **3D designs**, with the plugin in `../plugins/design3d`, the same on Android: parts and mechanisms you can turn, change with
  sliders, try out in a simulation and print, in a panel beside the chat. The tools lead the agent through 19 steps, from
  what the thing must do to stress tests and a review, and refuse what comes too early. It needs Node.js.
- **Sub-agents**, several conversations at once, messages to the agent while it works, `/compact`.

Optional: GStreamer with its GTK 4 plugin for the camera, Evolution Data Server for the calendar, `gir1.2-geoclue-2.0` for
the location.

## Parts

| Folder | What it is |
|---|---|
| `../agent/core/` | The agent engine, the same one as in the Android app. |
| `daemon/` | A small Java background process: runs the agent, tools, permissions, MCP, skills and storage. |
| `ui/` | The window: Python and GTK 4 with libadwaita. WebKitGTK runs in a process of its own, only while a page is open, and in the window only to preview an Office file. |

The window starts the daemon when needed and talks to it over a private Unix socket, one JSON object per line. Closing
the window does not stop the agent: you get a notification when it finishes or needs you. The daemon ends by itself
half a minute after it has nothing left to do. Voice runs in a third process, which ends after 40 seconds unused.

## Protection

With "Protect my files" on (the default), commands run in a [bubblewrap](https://github.com/containers/bubblewrap)
sandbox. They can change only the conversation's folder, and cannot see your keys, browser profiles or other hidden
files in your home. This also means no `sudo` and no direct access to the desktop. Servers keep running after their
command, until the conversation is deleted, the background process ends, or 2 hours after its last activity.
The network stays open, and other visible files in your home can be read. If the sandbox cannot start, commands are
refused, not run without it.

Claude Code runs in the sandbox as a whole, since it has file and command tools of its own.

MCP servers and plugins run outside the sandbox, with everything you can do.

API keys and saved passwords are in the system keyring. Without one, API keys stay in `~/.config/agentic-desktop`, in a
file only you can read.

Routines and alarms are systemd user timers (`~/.config/systemd/user/agentic-*`), written only when you have some. They
need the computer on and awake. `./install.sh remove` removes them.

## Keys

Enter sends, Shift+Enter starts a new line, Esc stops, Ctrl+N new conversation, Ctrl+K search, Ctrl+, settings, F9 sidebar.

## Tests

    tests/run.sh                      # everything, against a scripted model server; nothing appears on your screen
    cd tests && python3 measure.py    # start time, memory, processor use
    cd tests && python3 screens.py /tmp/screens dark

The window tests need `gnome-shell`, which they run headless. Those of the 3D plugin need Node 20 or newer and its
downloads, or are skipped; `tests/design3d/phone.mjs` tries its viewer in Chromium with a phone's screen and touches,
and `tests/screens_design.py FOLDER [light|dark]` its panel in the window.

## Licenses

GPLv3, as Agentic Termux. The fonts Inter and OpenMono are under the SIL Open Font License; the icons come from
the Android app.

The 3D plugin downloads these: replicad and three.js (MIT), OpenCascade (LGPL 2.1), MuJoCo (Apache 2.0).

Voice downloads these on demand; they are not included: sherpa-onnx, ONNX Runtime, piper-phonemize with espeak-ng, and the
Kokoro, Whisper and Silero VAD models, each under its own license.
