"""A display that exists only inside this process.

WebKit draws and accepts input only in a window that is on a display. This is just enough of a
Wayland compositor to give it one: windows here never reach the user's desktop, what they draw
arrives as plain pixels, and clicks and keys can be sent to them like from real devices. It
listens on a socket pair, so nothing else can connect.

It must run in another process than the windows: GTK waits for answers without letting other
Python threads run.
"""
import mmap
import os
import selectors
import socket
import struct
import threading
import time
from collections import deque

# Requests by interface: the types of their arguments. n new object, o object, u/i numbers,
# s text, h file descriptor, g untyped new object (interface, version, id).
REQUESTS = {
    "wl_display": ["n", "n"],
    "wl_registry": ["ug"],
    "wl_callback": [],
    "wl_compositor": ["n", "n"],
    "wl_shm": ["nhi", ""],
    "wl_shm_pool": ["niiiiu", "", "i"],
    "wl_buffer": [""],
    "wl_surface": ["", "oii", "iiii", "n", "o", "o", "", "i", "i", "iiii", "ii"],
    "wl_region": ["", "iiii", "iiii"],
    "wl_subcompositor": ["", "noo"],
    "wl_subsurface": ["", "ii", "o", "o", "", ""],
    "wl_seat": ["n", "n", "n", ""],
    "wl_pointer": ["uoii", ""],
    "wl_keyboard": [""],
    "wl_touch": [""],
    "wl_output": [""],
    "wl_data_device_manager": ["n", "no"],
    "wl_data_source": ["s", "", "u"],
    "wl_data_device": ["ooou", "ou", ""],
    "xdg_wm_base": ["", "n", "no", "u"],
    "xdg_positioner": ["", "ii", "iiii", "u", "u", "u", "ii", "", "ii", "u"],
    "xdg_surface": ["", "n", "noo", "iiii", "u"],
    "xdg_toplevel": ["", "o", "s", "s", "ouii", "ou", "ouu", "ii", "ii", "", "", "o", "", ""],
    "xdg_popup": ["", "ou", "ou"],
    "wp_cursor_shape_manager_v1": ["", "no", "no"],
    "wp_cursor_shape_device_v1": ["", "uu"],
}
GLOBALS = [("wl_compositor", 6), ("wl_shm", 1), ("wl_subcompositor", 1), ("wl_output", 4), ("wl_seat", 7),
           ("wl_data_device_manager", 3), ("xdg_wm_base", 6), ("wp_cursor_shape_manager_v1", 1)]
# What the first argument that makes an object makes, by (interface, opcode).
MAKES = {
    ("wl_display", 0): "wl_callback", ("wl_display", 1): "wl_registry",
    ("wl_compositor", 0): "wl_surface", ("wl_compositor", 1): "wl_region",
    ("wl_shm", 0): "wl_shm_pool", ("wl_shm_pool", 0): "wl_buffer", ("wl_surface", 3): "wl_callback",
    ("wl_subcompositor", 1): "wl_subsurface",
    ("wl_seat", 0): "wl_pointer", ("wl_seat", 1): "wl_keyboard", ("wl_seat", 2): "wl_touch",
    ("wl_data_device_manager", 0): "wl_data_source", ("wl_data_device_manager", 1): "wl_data_device",
    ("xdg_wm_base", 1): "xdg_positioner", ("xdg_wm_base", 2): "xdg_surface",
    ("xdg_surface", 1): "xdg_toplevel", ("xdg_surface", 2): "xdg_popup",
    ("wp_cursor_shape_manager_v1", 1): "wp_cursor_shape_device_v1",
    ("wp_cursor_shape_manager_v1", 2): "wp_cursor_shape_device_v1",
}
CURSORS = (None, "default", "context-menu", "help", "pointer", "progress", "wait", "cell", "crosshair", "text",
           "vertical-text", "alias", "copy", "move", "no-drop", "not-allowed", "grab", "grabbing", "e-resize",
           "n-resize", "ne-resize", "nw-resize", "s-resize", "se-resize", "sw-resize", "w-resize", "ew-resize",
           "ns-resize", "nesw-resize", "nwse-resize", "col-resize", "row-resize", "all-scroll", "zoom-in", "zoom-out")
FIRST_EXTRA_KEY = 200  # Keycodes from here on are given to characters the US layout does not have.
SHIFT, CONTROL, ALT, SUPER = 1, 4, 8, 64


def _us_keys():
    """keysym name or character -> (keycode, needs shift) on a US keyboard; evdev numbers."""
    keys = {}
    for start, plain, shifted in ((2, "1234567890-=", "!@#$%^&*()_+"), (16, "qwertyuiop[]", "QWERTYUIOP{}"),
                                  (30, "asdfghjkl;'`", "ASDFGHJKL:\"~"), (43, "\\zxcvbnm,./", "|ZXCVBNM<>?")):
        for i, (a, b) in enumerate(zip(plain, shifted)):
            keys[a], keys[b] = (start + i, False), (start + i, True)
    keys[" "] = (57, False)
    for name, code in {"Escape": 1, "BackSpace": 14, "Tab": 15, "Return": 28, "Control_L": 29, "Shift_L": 42, "Shift_R": 54,
                       "Alt_L": 56, "Super_L": 125, "Home": 102, "Up": 103, "Page_Up": 104, "Left": 105, "Right": 106,
                       "End": 107, "Down": 108, "Page_Down": 109, "Insert": 110, "Delete": 111, "KP_Enter": 96,
                       **{f"F{i}": 58 + i for i in range(1, 11)}, "F11": 87, "F12": 88}.items():
        keys[name] = (code, False)
    keys["ISO_Left_Tab"] = (15, True)
    return keys


class Thing:
    """A protocol object of the client."""

    def __init__(self, number, kind, version):
        self.id, self.kind, self.version = number, kind, version


class Compositor:
    """Runs on a thread of its own. Functions given to `do` run there."""

    def __init__(self, on_frame, on_cursor=None, on_window=None):
        """on_frame(surface) is called on the compositor's thread for each new picture, and with
        a surface whose buffer is None when a popup goes. on_window(surface) once its title is
        known, to set its size."""
        self._on_frame = on_frame
        self._on_window = on_window or (lambda surface: None)
        self._on_cursor = on_cursor or (lambda name: None)
        self._server, client = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        self.client_fd = client.detach()
        os.set_inheritable(self.client_fd, True)
        self._server.setblocking(False)
        self._wake_read, self._wake_write = os.pipe()
        os.set_blocking(self._wake_read, False)
        self._jobs = deque()
        self._timers = []
        self._things = {1: Thing(1, "wl_display", 1)}
        self._data = b""
        self._fds = deque()
        self._out = bytearray()
        self._serial = 0
        self._pointers, self._keyboards, self._outputs = [], [], []
        self._pointer_on = self._keyboard_on = None
        self._keys = _us_keys()
        self._extra = {}
        self._keymap = None
        self.scale = 1
        self.toplevels = []
        threading.Thread(target=self._loop, name="display", daemon=True).start()

    # ---------------------------------------------------------------- thread

    def do(self, function, *args):
        self._jobs.append((function, args))
        os.write(self._wake_write, b"x")

    def later(self, seconds, function, *args):
        """Only on the compositor's thread."""
        self._timers.append((time.monotonic() + seconds, function, args))

    def _loop(self):
        selector = selectors.DefaultSelector()
        selector.register(self._server, selectors.EVENT_READ)
        selector.register(self._wake_read, selectors.EVENT_READ)
        while True:
            now = time.monotonic()
            due = [t for t in self._timers if t[0] <= now]
            self._timers = [t for t in self._timers if t[0] > now]
            for _, function, args in due:
                function(*args)
            wait = max(0, min(t[0] for t in self._timers) - now) if self._timers else None
            if not self._flush():
                return
            for key, _ in selector.select(wait):
                if key.fileobj is self._server:
                    if not self._read():
                        return
                else:
                    try:
                        os.read(self._wake_read, 4096)
                    except BlockingIOError:
                        pass
            while self._jobs:
                function, args = self._jobs.popleft()
                function(*args)

    def _read(self):
        try:
            data, fds, _, _ = socket.recv_fds(self._server, 65536, 32)
        except BlockingIOError:
            return True
        except OSError:
            return False
        if not data:
            return False
        self._fds.extend(fds)
        self._data += data
        at = 0
        while len(self._data) - at >= 8:
            number, head = struct.unpack_from("=II", self._data, at)
            size = head >> 16
            if len(self._data) - at < size:
                break
            self._request(number, head & 0xffff, self._data[at + 8:at + size])
            at += size
        self._data = self._data[at:]
        return True

    # ---------------------------------------------------------------- wire

    def _request(self, number, opcode, data):
        thing = self._things.get(number)
        if not thing:
            return
        signatures = REQUESTS[thing.kind]
        if opcode >= len(signatures):
            return
        args, at = [], 0
        for kind in signatures[opcode]:
            if kind == "h":
                args.append(self._fds.popleft())
            elif kind in "sg":
                length, = struct.unpack_from("=I", data, at)
                text = data[at + 4:at + 4 + max(0, length - 1)].decode(errors="replace")
                at += 4 + (length + 3) // 4 * 4
                if kind == "g":
                    version, new = struct.unpack_from("=II", data, at)
                    at += 8
                    args.append((text, version, new))
                else:
                    args.append(text)
            else:
                value, = struct.unpack_from("=i" if kind == "i" else "=I", data, at)
                at += 4
                args.append(value)
        made = MAKES.get((thing.kind, opcode))
        if made:
            new = Thing(args[0], made, thing.version)
            self._things[new.id] = args[0] = new
        handler = getattr(self, f"_{thing.kind}_{opcode}", None)
        if handler:
            handler(thing, *args)
        elif signatures[opcode] == "" and opcode in (0, 1, 2, 3) and thing.kind not in ("wl_surface", "wl_shm_pool"):
            self._gone(thing)

    def _gone(self, thing):
        if self._things.pop(thing.id, None) and thing.id < 0xff000000:
            self._event(1, 1, "u", thing.id)
        for group in (self._pointers, self._keyboards, self._outputs):
            if thing in group:
                group.remove(thing)

    def _event(self, number, opcode, signature="", *args, fd=None):
        data = bytearray()
        for kind, value in zip(signature, args):
            if kind == "s":
                text = value.encode() + b"\0"
                data += struct.pack("=I", len(text)) + text + b"\0" * (-len(text) % 4)
            elif kind == "a":
                data += struct.pack("=I", len(value) * 4) + struct.pack(f"={len(value)}I", *value)
            elif kind == "f":
                data += struct.pack("=i", int(value * 256))
            else:
                data += struct.pack("=i" if kind == "i" else "=I", value)
        message = struct.pack("=II", number, (len(data) + 8) << 16 | opcode) + data
        if fd is None:
            self._out += message
        else:
            self._flush()
            self._server.setblocking(True)
            socket.send_fds(self._server, [message], [fd])
            self._server.setblocking(False)

    def _flush(self):
        if self._out:
            self._server.setblocking(True)
            try:
                self._server.sendall(self._out)
            except OSError:
                return False
            finally:
                self._server.setblocking(False)
            self._out.clear()
        return True

    def _next(self):
        self._serial += 1
        return self._serial

    @staticmethod
    def _now():
        return int(time.monotonic() * 1000) & 0x7fffffff

    # ---------------------------------------------------------------- globals

    def _wl_display_0(self, _, callback):
        self._event(callback.id, 0, "u", self._next())
        self._gone(callback)

    def _wl_display_1(self, _, registry):
        for i, (name, version) in enumerate(GLOBALS):
            self._event(registry.id, 0, "usu", i + 1, name, version)

    def _wl_registry_0(self, _, name, new):
        kind, version, number = new
        thing = Thing(number, kind, version)
        self._things[number] = thing
        if kind == "wl_shm":
            self._event(number, 0, "u", 0)
            self._event(number, 0, "u", 1)
        elif kind == "wl_seat":
            self._event(number, 0, "u", 3)
            if version >= 2:
                self._event(number, 1, "s", "seat0")
        elif kind == "wl_output":
            self._outputs.append(thing)
            self._describe_output(thing)

    def _describe_output(self, output):
        self._event(output.id, 0, "iiiiissi", 0, 0, 600, 340, 0, "Agent", "Browser", 0)
        self._event(output.id, 1, "uiii", 3, 1920 * self.scale, 1600 * self.scale, 60000)
        self._event(output.id, 3, "i", self.scale)
        self._event(output.id, 2)

    # ---------------------------------------------------------------- memory

    def _wl_shm_0(self, _, pool, fd, size):
        pool.map = mmap.mmap(fd, size, prot=mmap.PROT_READ)
        pool.fd = fd
        pool.buffers = 0
        pool.dead = False

    def _wl_shm_pool_0(self, pool, buffer, offset, width, height, stride, _format):
        buffer.pool, buffer.offset, buffer.width, buffer.height, buffer.stride = pool, offset, width, height, stride
        pool.buffers += 1

    def _wl_shm_pool_1(self, pool):
        pool.dead = True
        self._gone(pool)
        self._free(pool)

    def _wl_shm_pool_2(self, pool, size):
        pool.map = mmap.mmap(pool.fd, size, prot=mmap.PROT_READ)

    @staticmethod
    def _free(pool):
        if pool.dead and pool.buffers == 0 and pool.fd >= 0:
            os.close(pool.fd)
            pool.fd = -1
            pool.map = None

    def _wl_buffer_0(self, buffer):
        self._gone(buffer)
        buffer.pool.buffers -= 1
        self._free(buffer.pool)
        for thing in self._things.values():
            if thing.kind == "wl_surface" and thing.buffer is buffer:
                thing.buffer = None

    # ---------------------------------------------------------------- surfaces

    def _wl_compositor_0(self, _, surface):
        surface.buffer = surface.next = None
        surface.changed = False
        surface.frames = []
        surface.waiting = []
        surface.role = None
        surface.parent = None
        surface.x = surface.y = 0
        surface.geometry = (0, 0)
        surface.size = (0, 0)
        surface.title = ""
        surface.buffer_scale = 1
        surface.fps = 30
        surface.last_frame = 0.0
        surface.suspended = False
        if self._outputs:
            self._event(surface.id, 0, "u", self._outputs[0].id)

    def _wl_surface_0(self, surface):
        self._gone(surface)
        if surface in self.toplevels:
            self.toplevels.remove(surface)
        if self._pointer_on is surface:
            self._pointer_on = None
        if self._keyboard_on is surface:
            self._keyboard_on = None
        if surface.role == "popup" and surface.buffer:
            surface.buffer = None
            self._on_frame(surface)

    def _wl_surface_1(self, surface, buffer, x, y):
        surface.next = self._things.get(buffer)
        surface.changed = True

    def _wl_surface_3(self, surface, callback):
        surface.frames.append(callback)

    def _wl_surface_8(self, surface, scale):
        surface.buffer_scale = scale

    def _wl_surface_6(self, surface):
        surface.waiting += surface.frames
        surface.frames = []
        if surface.changed:
            surface.changed = False
            old, surface.buffer, surface.next = surface.buffer, surface.next, None
            if old and old is not surface.buffer and old.id in self._things:
                # Kept until now, so whoever starts looking gets the current picture at once.
                self._event(old.id, 0)
            if surface.role:
                self._on_frame(surface)
        elif surface.role and not surface.buffer:
            self._configure(surface)
        if surface.waiting:
            self.pace(surface)

    def pace(self, surface):
        """Asks for the next frame no sooner than the surface's rate allows; 0 waits for `release`."""
        if surface.fps <= 0 or getattr(surface, "timer", False):
            return
        surface.timer = True
        self.later(max(0.0, surface.last_frame + 1 / surface.fps - time.monotonic()), self._frame_done, surface)

    def _frame_done(self, surface):
        surface.timer = False
        surface.last_frame = time.monotonic()
        for callback in surface.waiting:
            if callback.id in self._things:
                self._event(callback.id, 0, "u", self._now())
                self._gone(callback)
        surface.waiting = []

    def pixels(self, surface):
        """The current picture: (memory, width, height, stride, scale), or None. BGRA, premultiplied."""
        b = surface.buffer
        if not b or not b.pool.map:
            return None
        view = memoryview(b.pool.map)[b.offset:b.offset + b.stride * b.height]
        return view, b.width, b.height, b.stride, surface.buffer_scale

    # ---------------------------------------------------------------- windows

    def _xdg_wm_base_2(self, _, xdg, surface):
        xdg.surface = self._things[surface]
        xdg.surface.xdg = xdg
        xdg.child = None

    def _xdg_wm_base_1(self, _, positioner):
        positioner.size, positioner.rect, positioner.offset = (1, 1), (0, 0, 1, 1), (0, 0)
        positioner.anchor = positioner.gravity = 0

    def _xdg_positioner_1(self, p, w, h):
        p.size = (w, h)

    def _xdg_positioner_2(self, p, *rect):
        p.rect = rect

    def _xdg_positioner_3(self, p, anchor):
        p.anchor = anchor

    def _xdg_positioner_4(self, p, gravity):
        p.gravity = gravity

    def _xdg_positioner_6(self, p, x, y):
        p.offset = (x, y)

    # Not things to delete, though they have no arguments.
    def _xdg_positioner_7(self, p):
        pass

    def _xdg_surface_1(self, xdg, toplevel):
        s = xdg.surface
        s.role, xdg.child, toplevel.surface = "toplevel", toplevel, s
        s.size = (1280, 800)
        self.toplevels.append(s)

    def _xdg_surface_2(self, xdg, popup, parent, positioner):
        s = xdg.surface
        s.role, xdg.child, popup.surface = "popup", popup, s
        s.parent = self._things[parent].surface
        self._place(s, self._things[positioner])

    def _place(self, s, p):
        x, y, w, h = p.rect
        # 1 top, 2 bottom, 3 left, 4 right, 5 top left, 6 bottom left, 7 top right, 8 bottom right
        left, right, top, bottom = (3, 5, 6), (4, 7, 8), (1, 5, 7), (2, 6, 8)
        px = x if p.anchor in left else x + w if p.anchor in right else x + w // 2
        py = y if p.anchor in top else y + h if p.anchor in bottom else y + h // 2
        pw, ph = p.size
        px -= pw if p.gravity in left else 0 if p.gravity in right else pw // 2
        py -= ph if p.gravity in top else 0 if p.gravity in bottom else ph // 2
        ww, wh = s.parent.size
        s.x = max(0, min(px + p.offset[0], max(0, ww - pw)))
        s.y = max(0, min(py + p.offset[1], max(0, wh - ph)))
        s.size = p.size

    def _xdg_surface_3(self, xdg, x, y, w, h):
        xdg.surface.geometry = (x, y)

    def _xdg_toplevel_2(self, toplevel, title):
        toplevel.surface.title = title
        self._on_window(toplevel.surface)

    def _xdg_toplevel_7(self, *_):
        pass

    # Maximize and the like: the size here is always ours to choose.
    _xdg_toplevel_9 = _xdg_toplevel_10 = _xdg_toplevel_12 = _xdg_toplevel_13 = _xdg_toplevel_7
    _wl_subsurface_4 = _wl_subsurface_5 = _xdg_toplevel_7

    def _xdg_popup_2(self, popup, positioner, token):
        self._place(popup.surface, self._things[positioner])
        self._event(popup.id, 2, "u", token)
        self._configure(popup.surface)

    def _configure(self, surface):
        xdg = surface.xdg
        w, h = surface.size
        if surface.role == "popup":
            self._event(xdg.child.id, 0, "iiii", surface.x, surface.y, w, h)
        else:
            # Maximized (1): this size exactly. Activated (4): pages think they have the focus.
            # Suspended (9): they are told that no one sees them.
            self._event(xdg.child.id, 0, "iia", w, h, [1, 4, 9] if surface.suspended else [1, 4])
        if self._things[surface.id].version >= 6:
            self._event(surface.id, 2, "i", self.scale)
        self._event(xdg.id, 0, "u", self._next())

    def resize(self, surface, width, height):
        surface.size = (width, height)
        self._configure(surface)

    def suspend(self, surface, on):
        if surface.suspended != on:
            surface.suspended = on
            self._configure(surface)

    def set_scale(self, scale):
        if scale != self.scale:
            self.scale = scale
            for output in self._outputs:
                self._describe_output(output)
            for surface in self.toplevels:
                self._configure(surface)

    def dismiss_popups(self, toplevel):
        for thing in list(self._things.values()):
            if thing.kind == "wl_surface" and thing.role == "popup" and self.root(thing) is toplevel:
                self._event(thing.xdg.child.id, 1)

    def root(self, surface):
        while surface.parent:
            surface = surface.parent
        return surface

    def position(self, surface):
        """Where its pixels start in its window."""
        x = y = 0
        while surface.parent:
            x += surface.x - surface.geometry[0]
            y += surface.y - surface.geometry[1]
            surface = surface.parent
            x += surface.geometry[0] if surface.parent else 0
            y += surface.geometry[1] if surface.parent else 0
        return x, y

    def popups(self, toplevel):
        return [t for t in self._things.values()
                if t.kind == "wl_surface" and t.role == "popup" and t.buffer and self.root(t) is toplevel]

    # ---------------------------------------------------------------- input

    def _wl_seat_0(self, _, pointer):
        self._pointers.append(pointer)

    def _wl_seat_1(self, _, keyboard):
        self._keyboards.append(keyboard)
        self._send_keymap(keyboard)
        if keyboard.version >= 4:
            self._event(keyboard.id, 5, "ii", 0, 600)  # Whoever forwards keys repeats them.

    def _send_keymap(self, keyboard):
        codes = "".join(f"<X{c}> = {c + 8};" for c in self._extra.values())
        symbols = "".join(f"key <X{c}> {{ [ U{ord(ch):04X} ] }};" for ch, c in self._extra.items())
        text = ('xkb_keymap { xkb_keycodes { include "evdev+aliases(qwerty)" ' + codes + ' };'
                'xkb_types { include "complete" }; xkb_compatibility { include "complete" };'
                'xkb_symbols { include "pc+us+inet(evdev)" ' + symbols + ' }; };').encode() + b"\0"
        fd = os.memfd_create("keymap")
        os.write(fd, text)
        self._event(keyboard.id, 0, "uu", 1, len(text), fd=fd)
        os.close(fd)

    def _wl_pointer_0(self, pointer, serial, surface, x, y):
        self._on_cursor("default" if surface else "none")

    def _wp_cursor_shape_device_v1_1(self, _, serial, shape):
        self._on_cursor(CURSORS[shape] if 0 < shape < len(CURSORS) else "default")

    def _aim(self, toplevel, x, y):
        """The surface at a point of the window, popups first, and the point in it."""
        for popup in reversed(self.popups(toplevel)):
            px, py = self.position(popup)
            w, h = popup.buffer.width / popup.buffer_scale, popup.buffer.height / popup.buffer_scale
            if px <= x < px + w and py <= y < py + h:
                return popup, x - px, y - py
        return toplevel, x + toplevel.geometry[0], y + toplevel.geometry[1]

    def pointer(self, toplevel, x, y):
        surface, sx, sy = self._aim(toplevel, x, y)
        for p in self._pointers:
            if self._pointer_on is not surface:
                if self._pointer_on:
                    self._event(p.id, 1, "uu", self._next(), self._pointer_on.id)
                self._event(p.id, 0, "uuff", self._next(), surface.id, sx, sy)
            else:
                self._event(p.id, 2, "uff", self._now(), sx, sy)
            self._pointer_frame(p)
        self._pointer_on = surface

    def _pointer_frame(self, p):
        if p.version >= 5:
            self._event(p.id, 5)

    def pointer_out(self):
        if self._pointer_on:
            for p in self._pointers:
                self._event(p.id, 1, "uu", self._next(), self._pointer_on.id)
                self._pointer_frame(p)
            self._pointer_on = None

    def button(self, button, down):
        """1 left, 2 middle, 3 right."""
        if down and self._pointer_on and self._pointer_on.role == "toplevel":
            self.dismiss_popups(self._pointer_on)
        if self._pointer_on:
            self._focus(self.root(self._pointer_on))
        for p in self._pointers:
            self._event(p.id, 3, "uuuu", self._next(), self._now(), {1: 0x110, 2: 0x112, 3: 0x111}.get(button, 0x110), int(down))
            self._pointer_frame(p)

    def scroll(self, dx, dy, smooth):
        """In pixels."""
        for p in self._pointers:
            if p.version >= 5:
                self._event(p.id, 6, "u", 1 if smooth else 0)
            for axis, delta in ((0, dy), (1, dx)):
                if delta:
                    self._event(p.id, 4, "uuf", self._now(), axis, delta)
                elif smooth and p.version >= 5:
                    self._event(p.id, 7, "uu", self._now(), axis)
            self._pointer_frame(p)

    def click(self, toplevel, x, y):
        self.pointer(toplevel, x, y)
        self.button(1, True)
        self.later(0.05, self.button, 1, False)

    def _focus(self, toplevel):
        if self._keyboard_on is toplevel:
            return
        for k in self._keyboards:
            if self._keyboard_on:
                self._event(k.id, 2, "uu", self._next(), self._keyboard_on.id)
            self._event(k.id, 1, "uua", self._next(), toplevel.id, [])
            self._event(k.id, 4, "uuuuu", self._next(), 0, 0, 0, 0)
        self._keyboard_on = toplevel

    def key(self, toplevel, name, down=None, modifiers=0):
        """Presses a key given by keysym name or character; `down` None presses and lets go."""
        self._focus(toplevel)
        code = self._keys.get(name)
        if not code:
            if len(name) != 1:
                return
            if name not in self._extra:
                if len(self._extra) >= 40:
                    self._extra.pop(next(iter(self._extra)))
                self._extra[name] = next(c for c in range(FIRST_EXTRA_KEY, 247) if c not in self._extra.values())
                for k in self._keyboards:
                    self._send_keymap(k)
            code = (self._extra[name], False)
        number, shifted = code
        state = modifiers | (SHIFT if shifted else 0)
        for k in self._keyboards:
            self._event(k.id, 4, "uuuuu", self._next(), state, 0, 0, 0)
            for pressed in ((True, False) if down is None else (down,)):
                self._event(k.id, 3, "uuuu", self._next(), self._now(), number, int(pressed))
            self._event(k.id, 4, "uuuuu", self._next(), 0 if down is None else modifiers, 0, 0, 0)

    def text(self, toplevel, text):
        for character in text:
            self.key(toplevel, "Return" if character == "\n" else "Tab" if character == "\t" else character)
