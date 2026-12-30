"""A scripted OpenAI-compatible server, so tests and screenshots need no model.

What it answers depends on words in the last user message.
"""
import json
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TABLE = """Here's the summary:

| Item | Value |
|---|---|
| Distribution | Ubuntu 26.04 |
| Kernel | `7.0.0-43-generic` |
| Free storage | 312 GB of 480 GB (35% used) |
| Uptime | 5 hours 24 minutes |

Everything looks **healthy**. Two things worth knowing:

- The report is in `report.md`
- Disk use grew by *4 GB* this week, mostly from [build caches](https://example.com)

```python
def free(path="/"):
    return shutil.disk_usage(path).free
```
"""

DASHBOARD = """Here is this computer at a glance:

```openui-lang
root = Stack([header, stats, tabs, note, actions])
header = CardHeader("Storage", "/home on this computer")
stats = Stack([Stat("Used", "168 GB", "+4 GB this week", "up"), Stat("Free", "312 GB", "-4 GB", "down"), Stat("Files", 41250)], "row")
tabs = Tabs([TabItem("By kind", [charts]), TabItem("Over time", [growth]), TabItem("Largest", [table])])
charts = Stack([Card([CardHeader("Share"), pie]), Card([CardHeader("GB each"), bars])], "row")
pie = PieChart(rows.name, rows.size, "donut")
bars = BarChart(rows.name, rows.size)
rows = [{name: "Projects", size: 71}, {name: "Media", size: 52}, {name: "Caches", size: 31}, {name: "Other", size: 14}]
growth = LineChart(["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"], [Series("Used", [160, 161, 161, 164, 166, 167, 168]), Series("Caches", [22, 24, 25, 27, 30, 30, 31])])
table = Table([Col("Folder", ["~/Projects/game", "~/Videos", "~/.cache"]), Col("Size (GB)", [38.5, 27, 19.25])])
note = Callout("Caches can go: **31 GB** is `safe to remove`.", "warning", "Growing")
actions = Buttons([Button("Clean caches", @ToAssistant("Clean the caches", {kinds: ["pip", "npm"]}), "primary"), Button("What is in there?", @ToAssistant("List the caches"))])
```
Tell me if you want details.
"""
FORM = """```openui-lang
$level = 3
$kind = "full"
root = Card([CardHeader("New backup", "Runs every night"), form, extra])
form = Form("backup", Buttons([Button("Create", @ToAssistant("Create this backup"), "primary"), Button("Reset", @Reset($level, $kind), "ghost"), Button("Remove", null, "danger")]), [name, mail, kind, level, notes, now])
name = FormControl("Name", Input("name", "Documents", "text", ["required"]), "Shown in the list")
mail = FormControl("Report to", Input("mail", "you@example.com", "email"))
kind = FormControl("Kind", Select("kind", [SelectItem("full", "Everything"), SelectItem("changes", "Only what changed")], "Choose", null, $kind))
level = FormControl("Compression", Slider("level", 0, 9, 1, $level))
notes = FormControl("Notes", TextArea("notes", "Anything to remember"))
now = Checkbox("now", "Run the first one now", true)
extra = Stack([Progress($level * 10, "Expected saving"), $kind == "full" ? Tags(["everything", "level " + $level]) : Callout("Needs a full backup first.")])
```
"""


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    requests = []
    keys = set()  # The Authorization headers seen.
    delay = 0.0

    def log_message(self, *args):
        pass

    def reply_json(self, data, status=200):
        body = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        Handler.keys.add(self.headers.get("Authorization"))
        if self.path.startswith("/v1/models"):
            self.reply_json({"data": [{"id": "mock-35b-vision", "context_length": 65536}]})
        else:
            self.reply_json({"error": "not found"}, 404)

    def chunk(self, delta, **extra):
        data = {"choices": [{"index": 0, "delta": delta}], **extra}
        self.wfile.write(b"data: " + json.dumps(data).encode() + b"\n\n")
        self.wfile.flush()
        time.sleep(self.delay)

    def stream(self, text, field="content"):
        for word in re.findall(r"\S+\s*|\s+", text):
            self.chunk({field: word})

    def call(self, name, args, index=0):
        # The same id in every response, as some servers do.
        self.chunk({"tool_calls": [{"index": index, "id": f"call_{index}", "type": "function",
                                    "function": {"name": name, "arguments": ""}}]})
        self.chunk({"tool_calls": [{"index": index, "function": {"arguments": json.dumps(args)}}]})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if not self.path.endswith("/chat/completions"):
            return self.reply_json({"error": "not found"}, 404)
        Handler.requests.append(body)
        messages = body["messages"]
        users = [m for m in messages if m["role"] == "user"]
        last = users[-1]["content"] if users else ""
        if isinstance(last, list):
            last = " ".join(p.get("text", "") for p in last)
        # Results since the last user message: how far this task has come.
        done = 0
        for m in reversed(messages):
            if m["role"] == "user":
                break
            done += m["role"] == "tool"
        if "FAIL" in last:
            return self.reply_json({"error": {"message": "bad request"}}, 400)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        try:
            self.script(last, done)
            self.wfile.write(b'data: {"choices":[],"usage":{"prompt_tokens":%d,"completion_tokens":50}}\n\n' % (1000 + 40 * len(messages)))
            self.wfile.write(b"data: [DONE]\n\n")
        except (BrokenPipeError, ConnectionResetError):
            pass

    def script(self, last, done):
        run = re.search(r"RUN (.+)", last)
        if "nobody is reading along" in last:  # A routine.
            tool = re.search(r"TOOL (\S+) (\{.*\})", last)
            if tool and done == 0:
                self.call(tool[1], json.loads(tool[2]))
            else:
                self.stream("[SILENT]" if "NOTHING" in last else "It stays dry today, so no umbrella. High of 17 °C.")
        elif "SILENT" in last:
            time.sleep(20)
        elif "SLOW" in last:
            for i in range(200):
                self.chunk({"content": f"word{i} "})
                time.sleep(0.05)
        elif "Computer" in last or "computer" in last:
            if done == 0:
                self.stream("Let's collect the distribution, free storage (df) and uptime, then write a short report.", "reasoning_content")
                self.call("shell", {"command": "uname -r; df -h / | tail -1"}, 0)
                self.call("shell", {"command": "uptime -p; echo done"}, 1)
            elif done == 2:
                self.call("write", {"path": "report.md", "content": "# Report\nAll good.\n"})
            else:
                self.stream(TABLE)
        elif (tool := re.search(r"TOOL (\S+) (\{.*\})", last)) and done == 0:
            self.call(tool[1], json.loads(tool[2]))
        elif "DASHBOARD" in last:
            self.stream(DASHBOARD)
        elif "FORM" in last:
            self.stream(FORM)
        elif run and done == 0:
            self.call("shell", {"command": run[1]})
        elif "READ" in last and done == 0:
            self.call("read", {"path": last.split("READ ")[1].strip()})
        elif "AGENTS" in last and done == 0:
            self.call("agent", {"description": "First half", "prompt": "RUN echo one"}, 0)
            self.call("agent", {"description": "Second half", "prompt": "RUN echo two"}, 1)
        else:
            self.stream("All finished, **nothing** else to do.")


def serve(port=0, delay=0.0):
    Handler.delay = delay
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


if __name__ == "__main__":
    serve(int(sys.argv[1]), float(sys.argv[2]) if len(sys.argv) > 2 else 0.02)
    threading.Event().wait()
