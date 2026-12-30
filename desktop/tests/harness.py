"""A daemon in a throwaway home directory, and a way to talk to it."""
import os
import queue
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT / "ui"), str(ROOT / "tests")]

import mock_llm  # noqa: E402
from agentic import client as client_module  # noqa: E402


class Daemon:
    """The only one per process: it is found through environment variables."""

    def __init__(self, delay=0.0):
        # Not in /tmp: the sandbox replaces that, and tests check what happens around it.
        base = Path.home() / ".cache" / "agentic-desktop-tests"
        base.mkdir(parents=True, exist_ok=True)
        self.home = Path(tempfile.mkdtemp(dir=base))
        self.runtime = Path(tempfile.mkdtemp(prefix="agentic-run-"))
        os.environ.update(HOME=str(self.home), XDG_RUNTIME_DIR=str(self.runtime))
        for name in ("XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "DBUS_SESSION_BUS_ADDRESS"):
            os.environ.pop(name, None)  # The last one: no notifications on the real desktop.
        os.environ["AGENTIC_CAMERA"] = "videotestsrc"  # Never the real one.
        os.environ["AGENTIC_MODELS_DEV"] = ""  # Tests do not need the network.
        self.llm = mock_llm.serve(delay=delay)
        self.work = self.home / "work"
        self.work.mkdir()

    def configure(self, client):
        client.ask("provider.save", name="Mock", baseUrl=f"http://127.0.0.1:{self.llm.server_port}/v1")

    def kill(self):
        out = subprocess.run(["pgrep", "-f", f"user.home={self.home} "], capture_output=True, text=True).stdout
        for pid in out.split():
            os.kill(int(pid), signal.SIGTERM)
        for _ in range(300):
            if not any(self._alive(pid) for pid in out.split()):
                break
            time.sleep(0.05)

    @staticmethod
    def _alive(pid):
        # A zombie has ended and only waits for us, its parent. But the first thread can be one while
        # others are still ending, and until the last has, the socket takes connections.
        try:
            tasks = os.listdir(f"/proc/{pid}/task")
            return len(tasks) > 1 or Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()[0] != "Z"
        except OSError:
            return False

    def close(self):
        self.kill()
        self.llm.shutdown()
        shutil.rmtree(self.home, ignore_errors=True)
        shutil.rmtree(self.runtime, ignore_errors=True)


def threads():
    """What the daemon of this test is doing, for when it does not answer."""
    out = subprocess.run(["pgrep", "-f", f"user.home={os.environ['HOME']} "], capture_output=True, text=True).stdout
    dumps = []
    for pid in out.split():
        try:
            dumps.append(f"daemon {pid}:\n" + subprocess.run(["jstack", pid], capture_output=True, text=True, timeout=10).stdout)
        except (OSError, subprocess.TimeoutExpired) as e:
            dumps.append(f"daemon {pid}: {e}")
    return "\n".join(dumps) or "no daemon is running"


class Client:
    """A window without the window: keeps its copy of items from events alone."""

    def __init__(self):
        self.queue = queue.Queue()
        self.events = []
        self.items = {}
        self.client = client_module.Client(lambda f, *a: self.queue.put((f, a)), self._event, self._lost)
        self.lost = False
        self.client.connect()

    def _lost(self):
        self.lost = True

    def _event(self, e):
        self.events.append(e)
        items = self.items.setdefault(e.get("conversation"), [])
        if e["event"] == "item.add":
            assert e["index"] == len(items), "items arrive in order"
            items.append(e["item"])
        elif e["event"] == "item.append":
            item = items[e["index"]]
            item[e["field"]] = (item.get(e["field"]) or "") + e["text"]
        elif e["event"] == "item.set":
            items[e["index"]] = e["item"]
        elif e["event"] == "item.truncate":
            del items[e["from"]:]

    def pump(self, until, timeout=20):
        end = time.monotonic() + timeout
        while not until():
            if self.lost:
                raise ConnectionError(f"the daemon ended; last events: {self.events[-5:]}")
            try:
                f, args = self.queue.get(timeout=max(0.01, end - time.monotonic()))
            except queue.Empty:
                raise TimeoutError(f"last events: {self.events[-5:]}\n{threads()}") from None
            f(*args)

    def ask(self, method, **params):
        answer = []
        self.client.call(method, lambda r, e: answer.append((r, e)), **params)
        self.pump(lambda: answer)
        result, error = answer[0]
        if error is not None:
            raise RuntimeError(error)
        return result

    def wait(self, event, conversation, timeout=20):
        """The next event of this kind that no earlier wait returned."""
        def find():
            return next((e for e in self.events if e["event"] == event and e.get("conversation") == conversation
                         and not e.get("seen") and (event != "question" or e.get("question"))), None)
        self.pump(find, timeout)
        found = find()
        found["seen"] = True
        return found

    def new(self, work, mode="free"):
        return self.ask("conversation.create", workDir=str(work), mode=mode)["id"]

    def run(self, conversation, text, **params):
        """Sends a message and waits for the end; the items it added."""
        before = len(self.items.get(conversation, []))
        self.ask("run.send", conversation=conversation, text=text, **params)
        self.finished = self.wait("finished", conversation)
        return self.items[conversation][before:]
