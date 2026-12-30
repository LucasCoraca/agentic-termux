"""The agent's browser, as a process of its own that exists only while there is a page.

This part holds the private display (headless.py) and passes messages on; the pages themselves are
in a second process (browser_page.py). It speaks JSON, one object per line:

- with the background process, over stdin and stdout: requests {id, m, b, ...} answered by
  {id, result} or {id, error}, and events {event, b, ...}. `b` names a browser.
- with a window that shows a page, over a socket: {watch, scale} starts pictures, input goes
  back. Pictures are in shared memory; the next one is sent when the last was drawn.

Nothing is copied or sent while nobody watches.
"""
import json
import math
import mmap
import os
import socket
import subprocess
import sys
import threading

from .headless import Compositor

WATCHED_FPS = 60
BUSY_FPS = 30
# After this long without the agent or a viewer, a page is told that it is hidden: it stops animating.
# Longer than the agent's longest wait.
BUSY_SECONDS = float(os.environ.get("AGENTIC_BROWSER_BUSY", 35))
IDLE_FPS = 2


class Viewer:
    """A window that shows one of the pages."""

    def __init__(self, host, sock):
        self.host = host
        self.sock = sock
        self.browser = None
        self.layers = {}  # surface -> its shared memory
        self.lock = threading.Lock()

    def send(self, message, fd=None):
        data = (json.dumps(message) + "\n").encode()
        try:
            with self.lock:
                if fd is None:
                    self.sock.sendall(data)
                else:
                    socket.send_fds(self.sock, [data], [fd])
        except OSError:
            self.host.display.do(self.host.drop, self)

    def frame(self, surface):
        layer = self.layers.get(surface)
        picture = self.host.display.pixels(surface)
        if not picture:
            if layer:
                del self.layers[surface]
                layer.close()
                self.send({"gone": layer.number})
            return
        if layer and layer.busy:
            layer.dirty = True
            return
        view, width, height, stride, scale = picture
        size = stride * height
        fd = None
        if not layer or layer.size < size:
            number = layer.number if layer else surface.id
            if layer:
                layer.close()
            layer = self.layers[surface] = Layer(number, size)
            fd = layer.fd
        layer.map[:size] = view
        layer.busy, layer.dirty = True, False
        x, y = self.host.display.position(surface)
        gx, gy = (0, 0) if surface.parent else surface.geometry
        self.send({"frame": layer.number, "w": width, "h": height, "stride": stride, "scale": scale, "x": x - gx, "y": y - gy,
                   "size": layer.size, "new": fd is not None, "main": not surface.parent}, fd)

    def drawn(self, number):
        for surface, layer in list(self.layers.items()):
            if layer.number == number:
                layer.busy = False
                if layer.dirty:
                    self.frame(surface)

    def clear(self):
        for layer in self.layers.values():
            layer.close()
        self.layers = {}


class Layer:
    def __init__(self, number, size):
        self.number, self.size = number, size
        self.fd = os.memfd_create("page", os.MFD_CLOEXEC)
        os.ftruncate(self.fd, size)
        self.map = mmap.mmap(self.fd, size)
        self.busy = self.dirty = False

    def close(self):
        self.map.close()
        os.close(self.fd)


class Host:
    """Everything here runs on the display's thread."""

    def __init__(self, socket_path, data, downloads):
        self.display = Compositor(self._frame, self._cursor, self._window)
        self.viewers = []
        self.sizes = {}    # browser -> size chosen by the agent
        self.fitted = {}   # browser -> size of the pane that shows it
        self.busy_until = {}
        self._pointed = None
        ours, theirs = socket.socketpair()
        self.pages = ours
        env = {k: v for k, v in os.environ.items() if k not in ("DISPLAY", "WAYLAND_DISPLAY", "DBUS_SESSION_BUS_ADDRESS", "GTK_IM_MODULE")}
        env.update(GDK_BACKEND="wayland", WAYLAND_SOCKET=str(self.display.client_fd), GSK_RENDERER="cairo", GTK_A11Y="none",
                   GSETTINGS_BACKEND="memory", GTK_IM_MODULE="gtk-im-context-simple", GTK_THEME="Adwaita")
        self.process = subprocess.Popen(
            [sys.executable, "-c", "import sys; from agentic.browser_page import main; main(int(sys.argv[1]), *sys.argv[2:])",
             str(theirs.fileno()), data, downloads],
            env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, pass_fds=(theirs.fileno(), self.display.client_fd))
        theirs.close()
        os.close(self.display.client_fd)
        try:
            os.unlink(socket_path)
        except FileNotFoundError:
            pass
        server = socket.socket(socket.AF_UNIX)
        server.bind(socket_path)  # In a folder only this user can enter.
        server.listen()
        threading.Thread(target=self._accept, args=(server,), daemon=True).start()
        threading.Thread(target=self._read_pages, daemon=True).start()

    # ---------------------------------------------------------------- messages

    def _read_pages(self):
        with self.pages.makefile("r", encoding="utf-8") as lines:
            for line in lines:
                self.display.do(self._from_pages, line)
        os._exit(1)  # Without pages there is nothing to do here; it is started again when needed.

    def _from_pages(self, line):
        message = json.loads(line)
        if message.get("event") == "choose":
            viewer = next((v for v in self.viewers if v.browser == message["b"]), None)
            if viewer:
                viewer.send(message)
            else:
                self.to_pages({"m": "chosen", "chooser": message["chooser"], "files": None, "unseen": True})
        elif isinstance(message.get("id"), list):  # Asked for by a window: [viewer, what for]
            viewer = next((v for v in self.viewers if id(v) == message["id"][0]), None)
            if viewer and "result" in message:
                viewer.send({message["id"][1]: message["result"]})
        else:
            self.to_daemon(message)

    def to_pages(self, message):
        try:
            self.pages.sendall((json.dumps(message) + "\n").encode())
        except OSError:
            pass

    @staticmethod
    def to_daemon(message):
        sys.stdout.write(json.dumps(message) + "\n")
        sys.stdout.flush()

    def from_daemon(self, line):
        message = json.loads(line)
        b, method = message.get("b"), message.get("m")
        if b:
            self._busy(b)
        handler = getattr(self, "do_" + method, None)
        if not handler:
            self.to_pages(message)
            return
        window = self._toplevel(b)
        try:
            result = handler(b, window, message)
            self.to_daemon({"id": message.get("id"), "result": result})
        except (LookupError, ValueError, TypeError, AttributeError) as e:
            self.to_daemon({"id": message.get("id"), "error": str(e) or "the browser has no page yet"})

    # ---------------------------------------------------------------- for the agent

    def do_click(self, b, window, m):
        self.display.click(window, m["x"], m["y"])
        for viewer in self.viewers:
            if viewer.browser == b:
                viewer.send({"tap": [m["x"], m["y"]]})

    def do_key(self, b, window, m):
        self.display.key(window, m["key"], modifiers=m.get("modifiers", 0))

    def do_viewport(self, b, window, m):
        """Sets the page's size; 0 goes back to the one that fits where it is shown."""
        if m["w"] > 0:
            self.sizes[b] = (m["w"], m["h"])
        else:
            self.sizes.pop(b, None)
        self._apply_size(b)
        return list(self.size(b))

    def do_closed(self, b, window, m):
        self.sizes.pop(b, None)
        self.fitted.pop(b, None)
        self.to_pages({"m": "close", "b": b})

    # ---------------------------------------------------------------- windows

    def size(self, b):
        return self.sizes.get(b) or self.fitted.get(b) or (1280, 800)

    def _toplevel(self, b):
        return next((t for t in self.display.toplevels if t.title == b), None)

    def _window(self, surface):
        surface.size = self.size(surface.title)
        self._pace(surface)

    def _apply_size(self, b):
        window = self._toplevel(b)
        size = self.size(b)
        if window and window.size != size:
            self.display.resize(window, *size)
        self.to_daemon({"event": "viewport", "b": b, "w": size[0], "h": size[1]})

    def _busy(self, b):
        """The agent is doing something there: animations run at a normal pace for a moment."""
        self.busy_until[b] = self.busy_until.get(b, 0) + 1
        self._pace_all(b)
        self.display.later(BUSY_SECONDS, self._not_busy, b)

    def _not_busy(self, b):
        self.busy_until[b] -= 1
        if not self.busy_until[b]:
            del self.busy_until[b]
        self._pace_all(b)

    def _pace_all(self, b):
        window = self._toplevel(b)
        if window:
            for surface in [window, *self.display.popups(window)]:
                self._pace(surface)

    def _pace(self, surface):
        b = self.display.root(surface).title
        fps = WATCHED_FPS if any(v.browser == b for v in self.viewers) else BUSY_FPS if b in self.busy_until else IDLE_FPS
        if not surface.parent and hasattr(surface, "xdg"):
            self.display.suspend(surface, fps == IDLE_FPS)
        if fps != surface.fps:
            faster = fps > surface.fps
            surface.fps = fps
            if faster and surface.waiting:
                self.display._frame_done(surface)

    def _frame(self, surface):
        b = self.display.root(surface).title
        for viewer in self.viewers:
            if viewer.browser == b:
                viewer.frame(surface)
        if surface.parent:
            self._pace(surface)

    def _cursor(self, name):
        for viewer in self.viewers:
            if viewer.browser == self._pointed:
                viewer.send({"cursor": name})

    # ---------------------------------------------------------------- for windows of the app

    def _accept(self, server):
        while True:
            sock, _ = server.accept()
            viewer = Viewer(self, sock)
            self.display.do(self.viewers.append, viewer)
            threading.Thread(target=self._read_viewer, args=(viewer,), daemon=True).start()

    def _read_viewer(self, viewer):
        try:
            with viewer.sock.makefile("r", encoding="utf-8") as lines:
                for line in lines:
                    self.display.do(self._from_viewer, viewer, json.loads(line))
        except (OSError, ValueError):
            pass
        self.display.do(self.drop, viewer)

    def drop(self, viewer):
        if viewer in self.viewers:
            self.viewers.remove(viewer)
            viewer.clear()
            viewer.sock.close()
            self._watched(viewer.browser)

    def _watched(self, b):
        if b:
            on = any(v.browser == b for v in self.viewers)
            self._pace_all(b)
            self.to_pages({"m": "watched", "b": b, "on": on})
            self.to_daemon({"event": "watched", "b": b, "on": on})

    def _from_viewer(self, viewer, m):
        if viewer not in self.viewers:
            return
        if "drawn" in m:
            viewer.drawn(m["drawn"])
            return
        if "watch" in m:
            before, viewer.browser = viewer.browser, m["watch"]
            viewer.clear()
            self._watched(before)
            self._watched(viewer.browser)
            self.display.set_scale(max(1, min(3, math.ceil(m.get("scale", 1)))))
            window = self._toplevel(viewer.browser)
            if window:
                for surface in [window, *self.display.popups(window)]:
                    viewer.frame(surface)
            return
        b = viewer.browser
        window = self._toplevel(b)
        if "fit" in m:
            w, h = m["fit"]
            self.fitted[b] = (max(240, min(1920, w)), max(240, min(1600, h)))
            self._apply_size(b)
        elif not window:
            pass
        elif "move" in m:
            self._pointed = b
            self.display.pointer(window, *m["move"])
        elif "leave" in m:
            self.display.pointer_out()
        elif "button" in m:
            button, down, x, y = m["button"]
            self._pointed = b
            self.display.pointer(window, x, y)
            self.display.button(button, down)
        elif "scroll" in m:
            self.display.scroll(*m["scroll"])
        elif "key" in m:
            name, down, modifiers = m["key"]
            self.display.key(window, name, down, modifiers)
        elif "text" in m:
            self.display.text(window, m["text"])
        elif "paste" in m:
            self.to_pages({"m": "insert", "b": b, "text": m["paste"]})
        elif "copy" in m:
            self.to_pages({"m": "selection", "b": b, "id": [id(viewer), "clipboard"]})
        elif "chosen" in m:
            self.to_pages({"m": "chosen", **m["chosen"]})


def main(socket_path, data, downloads):
    host = Host(socket_path, data, downloads)
    try:
        for line in sys.stdin:
            host.display.do(host.from_daemon, line)
    finally:
        host.process.terminate()  # The background process is gone or wants it to end.
        try:
            os.unlink(socket_path)
        except FileNotFoundError:
            pass
        os._exit(0)
