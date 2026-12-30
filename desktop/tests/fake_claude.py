#!/usr/bin/python3
"""Stands in for Claude Code in tests: the options, the events and the calls back to the app, without a model or an account."""
import json
import os
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

config = Path(os.environ["CLAUDE_CONFIG_DIR"])
argv = sys.argv[1:]


def say(**o):
    print(json.dumps(o), flush=True)


def option(name):
    return argv[argv.index(name) + 1] if name in argv else None


if argv[:2] == ["auth", "status"]:
    say(loggedIn=(config / "signed-in").exists())
    sys.exit()
if option("--input-format") == "stream-json":
    sys.stdin.readline()
    say(type="control_response", response={"response": {"models": [{"value": "default"}, {"value": "mock-large"}]}})
    sys.exit()

prompt = sys.stdin.read()
session = option("--resume") or "session-0001"
seen = config / "turns.jsonl"
with seen.open("a") as f:
    f.write(json.dumps({"argv": argv, "prompt": prompt, "system": os.environ.get("AGENT_CLAUDE_SYSTEM", "")}) + "\n")
url = json.loads(os.environ["AGENT_CLAUDE_MCP"])["mcpServers"]["phone"]["url"]


def rpc(method, **params):
    request = urllib.request.Request(url, json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params}).encode(),
                                     {"Content-Type": "application/json"})
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request) as r:
        return json.load(r)["result"]


def event(**e):
    say(type="stream_event", session_id=session, event=e)


def use(name, args, run):
    event(type="message_start")
    event(type="content_block_start", content_block={"type": "tool_use", "id": f"tool-{name}", "name": name})
    say(type="assistant", session_id=session, message={"content": [{"type": "tool_use", "id": f"tool-{name}", "name": name, "input": args}]})
    result = run()
    say(type="user", session_id=session, message={"content": [{"type": "tool_result", "tool_use_id": f"tool-{name}", "content": result}]})
    return result


def own(name, args, run):
    """A tool of its own: only after the app allowed it."""
    def asked():
        answer = json.loads(rpc("tools/call", name="approve", arguments={"tool_name": name, "input": args})["content"][0]["text"])
        return run(answer["updatedInput"]) if answer["behavior"] == "allow" else answer["message"]
    return use(name, args, asked)


def bash(args):
    p = subprocess.run(["bash", "-c", args["command"]], capture_output=True, text=True)
    return p.stdout + p.stderr


last = prompt.split("[The new message]\n")[-1].strip()
kind, _, rest = last.partition(" ")
if kind == "BASH":
    own("Bash", {"command": rest, "description": "Try it"}, bash)
elif kind == "APP":
    name, _, args = rest.partition(" ")
    args = json.loads(args)
    use("mcp__phone__" + name, args, lambda: rpc("tools/call", name=name, arguments=args)["content"][0]["text"])
elif kind == "TOOLS":
    use("ToolSearch", {}, lambda: " ".join(t["name"] for t in rpc("tools/list")["tools"]))
elif kind == "WAIT":
    time.sleep(30)
elif kind == "BROKEN":
    print("something went wrong", file=sys.stderr)
    sys.exit(3)
event(type="message_start")
for word in ("Claude ", "says ", "hello."):
    event(type="content_block_delta", delta={"type": "text_delta", "text": word})
say(type="result", subtype="success", is_error=False, result="Claude says hello.", session_id=session)
