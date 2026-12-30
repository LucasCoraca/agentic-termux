"""The connection to the background process that runs the agent."""
import json
import os
import signal
import socket
import struct
import subprocess
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def xdg(variable, fallback):
    return Path(os.environ.get(variable) or Path.home() / fallback) / "agentic-desktop"


def socket_path():
    runtime = os.environ.get("XDG_RUNTIME_DIR")
    base = Path(runtime) / "agentic-desktop" if runtime else xdg("XDG_CACHE_HOME", ".cache") / "run"
    return base / "socket"


def installed_build():
    """Of the background process as it is on disk, as `bin/agentic-daemon` tells it to the one it starts."""
    try:
        jar = os.stat(ROOT / "daemon/build/install/daemon/lib/daemon.jar")
        return f"{int(jar.st_mtime)}-{jar.st_size}"
    except OSError:
        return None


class Client:
    """Requests and events over the daemon's socket.

    Callbacks are run through `post`, which hands them to the UI thread.
    """

    def __init__(self, post, on_event, on_lost):
        self._post = post
        self._on_event = on_event
        self._on_lost = on_lost
        self._sock = None
        self._waiting = {}
        self._next = 1
        self._lock = threading.Lock()

    def connect(self, timeout=20):
        """Connects, starting the daemon if it is not running. Blocking."""
        path = str(socket_path())
        started = None
        deadline = time.monotonic() + timeout
        while True:
            sock = socket.socket(socket.AF_UNIX)
            try:
                sock.connect(path)
                break
            except OSError:
                sock.close()
            if started is None:
                started = self._start_daemon()
            elif started.poll():
                raise RuntimeError(f"The agent's background process did not start. See {self.log_file()}")
            elif started.poll() == 0:  # Another one had the lock. If that one was ending, it takes a new one.
                time.sleep(0.1)
                started = None
            if time.monotonic() > deadline:
                raise RuntimeError(f"The agent's background process does not answer. See {self.log_file()}")
            time.sleep(0.02)
        self._sock = sock
        threading.Thread(target=self._read, args=(sock,), daemon=True).start()

    @staticmethod
    def log_file():
        return xdg("XDG_CACHE_HOME", ".cache") / "daemon.log"

    def _start_daemon(self):
        log = self.log_file()
        log.parent.mkdir(parents=True, exist_ok=True)
        with open(log, "w") as out:
            return subprocess.Popen([str(ROOT / "bin" / "agentic-daemon")], stdin=subprocess.DEVNULL,
                                    stdout=out, stderr=out, start_new_session=True, cwd="/")

    def _read(self, sock):
        try:
            with sock.makefile("r", encoding="utf-8", newline="\n") as lines:
                for line in lines:
                    message = json.loads(line)
                    if "event" in message:
                        self._post(self._on_event, message)
                    else:
                        with self._lock:
                            done = self._waiting.pop(message["id"], None)
                        if done:
                            self._post(done, message.get("result"), message.get("error"))
        except OSError:
            pass
        self._post(self._on_lost)

    def call(self, method, done=None, **params):
        """Sends a request; `done(result, error)` gets the answer."""
        with self._lock:
            number = self._next
            self._next += 1
            if done:
                self._waiting[number] = done
        line = json.dumps({"id": number, "method": method, "params": params}) + "\n"
        try:
            self._sock.sendall(line.encode())
        except OSError:
            pass  # The reader notices and says so.

    def end_daemon(self):
        """Ends the process at the other end; it saves first. `on_lost` is called when it is gone."""
        pid = struct.unpack("3i", self._sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[0]
        os.kill(pid, signal.SIGTERM)

    def close(self):
        if self._sock:
            self._sock.close()
