# Agentic Termux plugins

A plugin sets up a service in Termux and gives the agent what it needs to use it:

- **tools**: shell commands the agent calls with arguments
- **MCP servers**
- **skills**
- **instructions** for the agent
- **environment variables** for its shell

People install plugins from the **Plugins** screen (⋮ menu → Plugins, or Settings → Plugins). On that screen they can also:

- give a plugin its settings, such as tokens
- turn it off
- update it
- remove it

This folder is the default plugin repository. Anyone can host another one (see [Publishing a repository](#publishing-a-repository)).

## A plugin

A plugin is a folder with a `plugin.json` and any files it needs:

```
slack/
  plugin.json
  icon.png        (square PNG, 192×192 is plenty)
  slack.sh
```

```jsonc
{
  "id": "slack",                       // lowercase letters, digits, dashes; same as the folder
  "name": "Slack",
  "version": "1.0.0",                  // bump it to offer an update
  "description": "Read channels and post messages in your Slack workspace.",
  "author": "You",
  "homepage": "https://api.slack.com/apps",
  "icon": "icon.png",

  // Setup, run when the plugin is installed or updated:
  "packages": ["curl", "jq"],          // Termux packages (see below)
  "install": "…",                      // then any shell command, run in the plugin's folder
  "uninstall": "…",                    // optional, run before the folder is deleted

  // Settings the user fills in. They reach every command as environment variables.
  "config": [
    {"key": "SLACK_BOT_TOKEN", "label": "Bot token", "type": "secret", "required": true,
     "help": "Where to get it."}
  ],

  // Tools for the agent. Each is named <id>__<name> (slack__send_message).
  "tools": [
    {
      "name": "send_message",
      "description": "Post a message to a Slack channel.",
      "parameters": {                  // JSON Schema of the arguments
        "type": "object",
        "properties": {"channel": {"type": "string"}, "text": {"type": "string"}},
        "required": ["channel", "text"]
      },
      "command": "sh \"$PLUGIN_DIR/slack.sh\" send_message",
      "approval": "ask",               // "auto" lets the agent run it without asking (for read-only tools)
      "timeout": 120                   // seconds
    }
  ],

  "mcpServers": {                      // optional, same format as mcp.json; ${KEY} is a setting
    "server": {"command": "npx", "args": ["-y", "some-mcp-server"], "env": {"TOKEN": "${SLACK_BOT_TOKEN}"}}
  },
  "skills": "skills",                  // optional folder of skills (<name>/SKILL.md)
  "view": {                            // optional page the app shows in a panel of its own (see "Views")
    "title": "My things",
    "command": "node", "args": ["${PLUGIN_DIR}/view.mjs"],
    "path": "d/{thing}/",              // added to the printed address; {thing} is an argument of the tool
    "open": ["show"]                   // the tools whose calls offer the page
  },
  "prompt": "Instructions added to the agent's system prompt while the plugin is on.",
  "shellEnv": ["GH_TOKEN"]             // settings exported to every shell command the agent runs
}
```

Only `id` is required. A plugin can be just packages and a prompt, like Node.js. It can export a token for a CLI and rely on the agent's shell, like GitHub. Or it can be a set of tools, like Slack.

### Views

The command prints an address, `http://127.0.0.1:PORT/SECRET/`, and serves pages there until its standard input closes. The app shows them inside its own interface, without anything of a browser, and puts its colours after the `#`: `app=dark&bg=161616&…`. A page speaks to the app with `(window.app ?? webkit.messageHandlers.app).postMessage(JSON.stringify(message))`: `{"say": "…"}` goes to the agent as the user's message, `{"title": "…", "status": "…"}` fills the bar above the page. While a server of the plugin runs, `AGENT_VIEWS=1` tells it that the app has views. The secret in the address and a check of the `Host` header keep other apps out.

### Tool commands

A tool's `command` runs in the Termux shell, in the conversation's working folder. It gets:

| | |
|---|---|
| `$ARG_<NAME>` | each top-level argument (`$ARG_CHANNEL`, `$ARG_TEXT`); objects and arrays as JSON |
| stdin and `$TOOL_ARGS` | all the arguments as JSON (use `jq` for nested ones) |
| `$PLUGIN_DIR`, `$PLUGIN_ID` | the plugin's folder and id |
| the settings | `$SLACK_BOT_TOKEN`… (blank optional settings get their default) |

What it prints is the result the agent sees. If it exits with a non-zero code, the agent sees an error plus whatever it printed to stderr. Output is cut at 60,000 characters.

### Packages

Use `packages` rather than `pkg install` in `install`. Termux packages expect the whole system to be up to date. Installing `curl` next to older libraries it depends on can leave it unable to start.

The app avoids this: it installs the packages together with upgrades of every installed package they depend on. It doesn't upgrade anything else.

### Settings

Each setting needs a `key` and has a `type`:

- **Key:** a valid environment variable name.
- **Type:**
  - `text` (the default)
  - `secret`, shown as a password field
  - `number`
  - `boolean`, a checkbox
  - `choice`, with `"options": [...]`

Settings marked `required` must be filled in before the plugin's tools are given to the agent. Values are stored in the app's private storage, not in the plugin's folder, so they survive updates.

## Publishing a repository

A repository is an `index.json` on any static web server; a GitHub repository's raw files work:

```
my-plugins/
  build_index.py        (copy it from here)
  index.json            (generated)
  my-plugin/plugin.json
  my-plugin/…
```

Run `python3 build_index.py` after every change. It lists each plugin with the SHA-256 of every file. The app checks those checksums when it downloads a plugin, and refuses files that changed after the index was built. Commit everything, then add the raw URL of `index.json` in Plugins → ⚙ → Add:

```
https://raw.githubusercontent.com/<user>/<repo>/main/index.json
```

## Local plugins

To try a plugin without publishing it, put its folder in `~/.agent/plugins/<id>/`. The agent can write it there too. It shows up under Installed as a local plugin. Tap **Run setup** if it has packages or an install command.

## Trust

A plugin runs code in Termux with the same access as the agent's shell. Before installing, the Plugins screen shows:

- what the plugin installs and runs
- the tools it adds, and which of them run without asking
- what settings it asks for

Only install plugins from sources you trust.
