"""Watching and using the agent's browser: in the side panel, or in a small floating view.

The page itself is in another process (browser_host.py). It sends pictures only while a view here
is on screen, and the next one only once the last was drawn.
"""
import json
import mmap
import os
import socket
import threading

from gi.repository import Gdk, Gio, GLib, Gsk, Graphene, Gtk, Pango

from . import items
from .items import VERTICAL, icon_button
from .settings import SettingsDialog

RIPPLE = 0.7  # Seconds
MARGIN = 12
BAR = 40
KEPT_KEYS = {Gdk.KEY_F9, Gdk.KEY_F10, Gdk.KEY_F11}  # The window's own.
MODIFIERS = ((Gdk.ModifierType.SHIFT_MASK, 1), (Gdk.ModifierType.CONTROL_MASK, 4), (Gdk.ModifierType.ALT_MASK, 8),
             (Gdk.ModifierType.SUPER_MASK, 64))


class Link:
    """The connection of one view to the page process. Reads on a thread, answers on the main loop."""

    def __init__(self, path, on_message, on_end):
        self._sock = socket.socket(socket.AF_UNIX)
        self._sock.connect(path)
        self._on_message, self._on_end = on_message, on_end
        self._maps = {}
        self.closed = False
        threading.Thread(target=self._read, daemon=True).start()

    def send(self, **message):
        if not self.closed:
            try:
                self._sock.sendall((json.dumps(message) + "\n").encode())
            except OSError:
                pass

    def close(self):
        self.closed = True
        try:
            self._sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass

    def _read(self):
        data, fds = b"", []
        try:
            while True:
                part, new, _, _ = socket.recv_fds(self._sock, 65536, 8)
                if not part:
                    break
                fds += new
                *lines, data = (data + part).split(b"\n")
                for line in lines:
                    self._handle(json.loads(line), fds)
        except (OSError, ValueError):
            pass
        for fd in fds:
            os.close(fd)
        self._sock.close()
        GLib.idle_add(self._end)

    def _end(self):
        if not self.closed:
            self.closed = True
            self._on_end()

    def _handle(self, m, fds):
        if "frame" in m:
            if m["new"]:
                fd = fds.pop(0)
                self._maps[m["frame"]] = mmap.mmap(fd, m["size"], prot=mmap.PROT_READ)
                os.close(fd)
            pixels = GLib.Bytes.new(self._maps[m["frame"]][:m["stride"] * m["h"]])
            m["texture"] = Gdk.MemoryTexture.new(m["w"], m["h"], Gdk.MemoryFormat.B8G8R8A8_PREMULTIPLIED, pixels, m["stride"])
        elif "gone" in m:
            self._maps.pop(m["gone"], None)
        GLib.idle_add(self._deliver, m, priority=GLib.PRIORITY_DEFAULT)

    def _deliver(self, m):
        if not self.closed:
            self._on_message(m)


class PageView(Gtk.Widget):
    """Shows a page as large as it fits, and passes the user's mouse and keys on to it."""

    def __init__(self, path, fits):
        """fits: whether the page takes the size of this view, unless the agent chose another."""
        super().__init__(focusable=True, overflow=Gtk.Overflow.HIDDEN, hexpand=True, vexpand=True, css_classes=["page-view"])
        self.path = path
        self.browser = None
        self._fits = fits
        self._link = None
        self._layers = {}
        self._main = None  # The number of the layer that is the page; others are menus over it.
        self._undrawn = []
        self._ripple = None
        self._ticking = 0
        self._move = None
        self._down = set()
        self._size = None
        self._fit_source = 0
        self._window = None
        motion = Gtk.EventControllerMotion()
        motion.connect("motion", self._moved)
        motion.connect("leave", lambda _: self._send(leave=True))
        self.add_controller(motion)
        click = Gtk.GestureClick(button=0)
        click.connect("pressed", lambda g, n, x, y: self._button(g, x, y, True))
        click.connect("released", lambda g, n, x, y: self._button(g, x, y, False))
        self.add_controller(click)
        scroll = Gtk.EventControllerScroll(flags=Gtk.EventControllerScrollFlags.BOTH_AXES)
        scroll.connect("scroll", self._scrolled)
        self.add_controller(scroll)
        keys = Gtk.EventControllerKey()
        im = Gtk.IMMulticontext()  # Accents and other input methods.
        im.connect("commit", lambda _, text: self._send(text=text))
        keys.set_im_context(im)
        keys.connect("key-pressed", self._key_pressed)
        keys.connect("key-released", self._key_released)
        self.add_controller(keys)

    # ---------------------------------------------------------------- connection

    def show(self, browser):
        if browser != self.browser:
            self.browser = browser
            self._forget()
        self._update()

    def do_map(self):
        Gtk.Widget.do_map(self)
        self._window = self.get_root()
        self._window_handler = self._window.connect("notify::suspended", lambda *_: self._update())
        self._update()

    def do_unmap(self):
        self._window.disconnect(self._window_handler)
        self._window = None
        self._update()
        Gtk.Widget.do_unmap(self)

    def _update(self):
        """Connected exactly while someone can see it."""
        wanted = bool(self.browser and self._window and not self._window.is_suspended())
        if self._link and (not wanted or self._link.browser != self.browser):
            self._link.close()
            self._link = None
        if wanted and not self._link:
            try:
                self._link = Link(self.path, self._message, self._ended)
            except OSError:
                return  # Not started yet; the next news about browsers tries again.
            self._link.browser = self.browser
            self._link.send(watch=self.browser, scale=self.get_scale_factor())
            self._size = None
            self._fit()

    def _ended(self):
        self._link = None
        self._forget()

    def _forget(self):
        self._layers, self._main, self._undrawn = {}, None, []
        self.queue_draw()

    def _send(self, **message):
        if self._link:
            self._link.send(**message)

    def _message(self, m):
        if "frame" in m:
            self._layers[m["frame"]] = m
            if m["main"]:
                self._main = m["frame"]
            self._undrawn.append(m["frame"])
            self.queue_draw()
            self._tick_on()
        elif "gone" in m:
            self._layers.pop(m["gone"], None)
            self.queue_draw()
        elif "cursor" in m:
            self.set_cursor(Gdk.Cursor.new_from_name(m["cursor"]))
        elif "tap" in m:
            self._ripple = (*m["tap"], GLib.get_monotonic_time())
            self._tick_on()
        elif "clipboard" in m:
            if m["clipboard"]:
                self.get_clipboard().set(m["clipboard"])
        elif m.get("event") == "choose":
            self._choose(m)

    # ---------------------------------------------------------------- drawing

    def _tick_on(self):
        if not self._ticking:
            self._ticking = self.add_tick_callback(self._tick)

    def _tick(self, *_):
        # The frame clock runs only while the view is really shown, so this holds back the page too.
        for number in self._undrawn:
            self._send(drawn=number)
        self._undrawn = []
        if self._move:
            self._send(move=self._move)
            self._move = None
        if self._ripple:
            if GLib.get_monotonic_time() - self._ripple[2] > RIPPLE * 1e6:
                self._ripple = None
            self.queue_draw()
            return GLib.SOURCE_CONTINUE
        self._ticking = 0
        return GLib.SOURCE_REMOVE

    def _shape(self):
        page = self._layers.get(self._main)
        return (page["w"] / page["scale"], page["h"] / page["scale"]) if page else None

    def _place(self):
        """Scale and left edge of the page here."""
        shape = self._shape()
        if not shape or not self.get_width():
            return 1, 0
        scale = min(self.get_width() / shape[0], self.get_height() / shape[1])
        if abs(scale - 1) < .02:
            scale = 1  # Sharp, while a new size is on its way.
        return scale, max(0, (self.get_width() - shape[0] * scale) / 2)

    def do_snapshot(self, snapshot):
        if not self._layers:
            return
        scale, left = self._place()
        ratio = self.get_scale_factor()
        for number, m in sorted(self._layers.items(), key=lambda pair: pair[0] != self._main):
            rect = Graphene.Rect().init(left + m["x"] * scale, m["y"] * scale, m["w"] / m["scale"] * scale, m["h"] / m["scale"] * scale)
            exact = abs(rect.size.width * ratio - m["w"]) < 1
            snapshot.append_scaled_texture(m["texture"], Gsk.ScalingFilter.NEAREST if exact else Gsk.ScalingFilter.TRILINEAR, rect)
        if self._ripple:
            x, y, start = self._ripple
            t = min(1, (GLib.get_monotonic_time() - start) / 1e6 / RIPPLE)
            radius = 6 + 20 * (1 - (1 - t) ** 3)
            color = self.get_color()  # The accent, from the style.
            color.alpha *= .55 * (1 - t)
            circle = Gsk.RoundedRect()
            circle.init_from_rect(Graphene.Rect().init(left + x * scale - radius, y * scale - radius, 2 * radius, 2 * radius), radius)
            snapshot.push_rounded_clip(circle)
            snapshot.append_color(color, circle.bounds)
            snapshot.pop()

    def do_size_allocate(self, width, height, baseline):
        if self._fits and not self._fit_source:
            self._fit_source = GLib.timeout_add(150, self._fit)

    def _fit(self):
        self._fit_source = 0
        size = self.get_width(), self.get_height()
        if self._fits and self._link and size != self._size and size[0] > 50:
            self._size = size
            self._send(fit=size)
        return GLib.SOURCE_REMOVE

    # ---------------------------------------------------------------- input

    def _at(self, x, y):
        scale, left = self._place()
        return round((x - left) / scale, 2), round(y / scale, 2)

    def _moved(self, _, x, y):
        self._move = self._at(x, y)
        self._tick_on()

    def _button(self, gesture, x, y, down):
        self._move = None
        self.grab_focus()
        self._send(button=(gesture.get_current_button(), down, *self._at(x, y)))

    def _scrolled(self, controller, dx, dy):
        wheel = controller.get_unit() == Gdk.ScrollUnit.WHEEL
        step = 60 if wheel else 1
        self._send(scroll=(dx * step, dy * step, not wheel))
        return True

    def _key_pressed(self, _, keyval, code, state):
        if keyval in KEPT_KEYS:
            return False
        control = state & Gdk.ModifierType.CONTROL_MASK
        letter = chr(Gdk.keyval_to_unicode(Gdk.keyval_to_lower(keyval)))
        if control and letter in "cx":
            self._send(copy=True)
        if control and letter == "v":
            self.get_clipboard().read_text_async(None, self._pasted)
            return True
        name = self._key_name(keyval)
        self._down.add(name)
        self._send(key=(name, True, sum(bit for mask, bit in MODIFIERS if state & mask)))
        return True

    def _key_released(self, _, keyval, code, state):
        name = self._key_name(keyval)
        if name in self._down:  # Others were typed as text.
            self._down.discard(name)
            self._send(key=(name, False, sum(bit for mask, bit in MODIFIERS if state & mask)))

    @staticmethod
    def _key_name(keyval):
        character = chr(Gdk.keyval_to_unicode(keyval))
        return character if character.isprintable() else Gdk.keyval_name(keyval) or ""

    def _pasted(self, clipboard, result):
        try:
            text = clipboard.read_text_finish(result)
        except GLib.Error:
            return
        if text:
            self._send(paste=text)

    def _choose(self, m):
        link = self._link

        def done(dialog, result):
            try:
                chosen = dialog.open_multiple_finish(result) if m["multiple"] else [dialog.open_finish(result)]
                files = [f.get_path() for f in chosen if f.get_path()]
            except GLib.Error:
                files = None
            link.send(chosen={"chooser": m["chooser"], "files": files})
        dialog = Gtk.FileDialog(title="Give the page a file")
        (dialog.open_multiple if m["multiple"] else dialog.open)(self.get_root(), None, done)


class Page(Gtk.Overlay):
    """A page with its progress and what the agent does there."""

    def __init__(self, path, fits):
        super().__init__(vexpand=True)
        self.view = PageView(path, fits)
        self.set_child(self.view)
        self._progress = Gtk.ProgressBar(valign=Gtk.Align.START, can_target=False, css_classes=["page-progress"])
        self.add_overlay(self._progress)
        self._action = Gtk.Label(ellipsize=Pango.EllipsizeMode.END, css_classes=["page-action"])
        self._revealer = Gtk.Revealer(child=self._action, transition_type=Gtk.RevealerTransitionType.CROSSFADE, can_target=False,
                                      halign=Gtk.Align.CENTER, valign=Gtk.Align.END, margin_bottom=12, margin_start=12, margin_end=12)
        self.add_overlay(self._revealer)

    def update(self, browser):
        self.view.show(browser["id"])
        self._progress.set_visible(bool(browser.get("loading")))
        self._progress.set_fraction(browser.get("progress", 100) / 100)
        if browser["action"]:
            self._action.set_text(f"Agent: {browser['action']}")
        self._revealer.set_reveal_child(bool(browser["action"]))


class Float(Gtk.Box):
    """A small view over the chat, to move and resize."""

    def __init__(self, path, on_full, on_close):
        super().__init__(orientation=VERTICAL, css_classes=["browser-float"], overflow=Gtk.Overflow.HIDDEN)
        bar = Gtk.Box(spacing=6, height_request=BAR, css_classes=["float-bar"], cursor=Gdk.Cursor.new_from_name("grab"))
        bar.append(items.icon("globe", 16, "secondary"))
        self._title = Gtk.Label(xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.END, css_classes=["float-title"])
        bar.append(self._title)
        bar.append(icon_button("fullscreen", "Show in the side panel", on_full, "small-icon", size=16))
        bar.append(icon_button("close", "Close the browser window", on_close, "small-icon", size=16))
        self.append(bar)
        self.page = Page(path, False)
        grip = Gtk.Image(icon_name="oc-resize-symbolic", pixel_size=16, halign=Gtk.Align.END, valign=Gtk.Align.END, width_request=28,
                         height_request=28, css_classes=["float-grip"], cursor=Gdk.Cursor.new_from_name("nwse-resize"))
        self.page.add_overlay(grip)
        self.append(self.page)
        for widget, begin, update in ((bar, self._begin_move, self._move), (grip, self._begin_size, self._resize)):
            drag = Gtk.GestureDrag()
            drag.connect("drag-begin", begin)
            drag.connect("drag-update", update)
            widget.add_controller(drag)
        self._ratio = 800 / 1280
        self._x = self._y = None
        self._width = 0
        self._start = None

    def update(self, browser, name):
        self._title.set_text(name)
        self.page.update(browser)
        self._ratio = browser["h"] / browser["w"]
        self.queue_resize()

    def rectangle(self, w, h):
        """Where it goes in a parent of this size: where it was put, but always inside."""
        width = self._width or min(420, .55 * w)
        width = max(min(200, w - 2 * MARGIN), min(width, w - 2 * MARGIN, (h - BAR - 2 * MARGIN) / self._ratio))
        height = BAR + width * self._ratio
        x = w - width - MARGIN if self._x is None else self._x
        y = MARGIN if self._y is None else self._y
        return round(max(0, min(x, w - width))), round(max(0, min(y, h - height))), round(width), round(height)

    def _here(self):
        parent = self.get_parent()
        return self.rectangle(parent.get_width(), parent.get_height())

    def _begin_move(self, gesture, x, y):
        self._start = *self._here()[:2], *gesture.get_widget().translate_coordinates(self.get_parent(), x, y)

    def _pointer(self, gesture, dx, dy):
        """How far the pointer went, counted in the parent, which stays put."""
        _, x, y = gesture.get_start_point()
        now = gesture.get_widget().translate_coordinates(self.get_parent(), x + dx, y + dy)
        return now[0] - self._start[2], now[1] - self._start[3]

    def _move(self, gesture, dx, dy):
        dx, dy = self._pointer(gesture, dx, dy)
        self._x, self._y = self._start[0] + dx, self._start[1] + dy
        self.queue_resize()

    def _begin_size(self, gesture, x, y):
        self._x, self._y = self._here()[:2]
        self._start = self.get_width(), 0, *gesture.get_widget().translate_coordinates(self.get_parent(), x, y)

    def _resize(self, gesture, dx, dy):
        dx, dy = self._pointer(gesture, dx, dy)
        self._width = max(200, self._start[0] + max(dx, dy / self._ratio))
        self.queue_resize()


class BrowserViews:
    """What the window has of the browser: a button while there is one, the panel and the floating view."""

    def __init__(self, window):
        self.window = window
        self.list = []
        self.shown = None      # The id of the browser on view
        self.mode = None       # None, "full" or "float"
        self._last_mode = "full"
        self._path = None
        self._available = False
        self._full = self._float = None
        self._placing = 0
        self.button = icon_button("globe", "Browser", self.toggle)
        self.button.set_visible(False)
        window.header_buttons.append(self.button)
        window.event_handlers.setdefault("browsers", []).append(lambda e: self._update(e["list"]))
        window.event_handlers.setdefault("settings", []).append(lambda e: self._settings(e["settings"]))

    def connected(self, settings):
        self._settings(settings)
        self.window.call("browser.list", lambda result, error: self._update(result or []))

    def _settings(self, settings):
        self._path, self._available = settings.get("browserSocket"), bool(settings.get("browserAvailable") and settings.get("browser"))
        self.button.set_visible(self._available or bool(self.list))

    def open(self, address):
        """Opens an address or file for the user, in the current conversation's browser."""
        if not self._available:
            launcher = Gtk.FileLauncher.new(Gio.File.new_for_path(address)) if address.startswith("/") else Gtk.UriLauncher.new(address)
            launcher.launch(self.window, None, None)
            return

        def done(result, error):
            if error:
                self.window.toast(error)
            else:
                self.shown = result
                self.show("full")
        self.window.with_conversation(lambda conversation: self.window.call("browser.open", done, conversation=conversation, url=address))

    # ---------------------------------------------------------------- what is there

    def _update(self, browsers):
        self.list = browsers
        self.button.set_visible(self._available or bool(browsers))
        if not browsers and self.mode:
            self.show(None)
        elif self.mode:
            self._refresh()

    def _browser(self):
        found = next((b for b in self.list if b["id"] == self.shown), None)
        if not found and self.list:
            found = next((b for b in self.list if b["conversation"] == self.window.current), self.list[0])
            self.shown = found["id"]
        return found

    def _name(self, browser):
        name = browser.get("label") or ("Main agent" if browser["conversation"] == self.window.current else browser.get("conversationTitle"))
        return f"{name} · done" if browser["ended"] else name or "Main agent"

    # ---------------------------------------------------------------- showing

    def toggle(self):
        if self.mode:
            self.show(None)
        elif not self.list:
            self.open("about:blank")
        else:
            mine = next((b for b in self.list if b["conversation"] == self.window.current), None)
            if mine and not any(b["id"] == self.shown and b["conversation"] == self.window.current for b in self.list):
                self.shown = mine["id"]
            self.show(self._last_mode)

    def show(self, mode):
        before, self.mode = self.mode, mode
        if mode:
            self._last_mode = mode
        if before == "full" and mode != "full" and self.window.panel.current == "browser":
            self.window.panel.close()
        if before == "float" and mode != "float":
            self.window.body.remove_overlay(self._float)
            self._float = None
        if mode == "full" and self.window.panel.current != "browser":
            if not self._full:
                self._full = Full(self)
            self.window.panel.open("browser", "Browser", self._full, self._full.actions, self._panel_closed)
        elif mode == "float" and before != "float":
            self._float = Float(self._path, lambda: self.show("full"), lambda: self.show(None))
            if not self._placing:
                self._placing = self.window.body.connect("get-child-position", self._place)
            self.window.body.add_overlay(self._float)
        (self.button.add_css_class if mode else self.button.remove_css_class)("on")
        if mode:
            self._refresh()

    def _panel_closed(self):
        if self.mode == "full":  # By its own button, or for something else to be shown there.
            self.mode = None
            self.button.remove_css_class("on")

    def _refresh(self):
        browser = self._browser()
        if not browser:
            return
        if self.mode == "full":
            self._full.page.view.path = self._path
            self._full.update(browser)
        else:
            self._float.update(browser, browser.get("title") or self._name(browser))

    def _place(self, body, widget, rectangle):
        if widget is not self._float:
            return False
        rectangle.x, rectangle.y, rectangle.width, rectangle.height = widget.rectangle(body.get_width(), body.get_height())
        return True


class Full(Gtk.Box):
    """The browser in the side panel."""

    def __init__(self, views):
        super().__init__(orientation=VERTICAL)
        self._views = views
        self._browser = None
        self._back = icon_button("back", "Back", lambda: self._navigate("back"))
        self._address = Gtk.Entry(placeholder_text="Search or type a URL", hexpand=True, css_classes=["address"],
                                  input_purpose=Gtk.InputPurpose.URL)
        self._address.connect("activate", self._go)
        self._editing = Gtk.EventControllerFocus()
        self._editing.connect("enter", lambda _: GLib.idle_add(self._address.select_region, 0, -1))
        self._editing.connect("leave", lambda _: self._show_address())
        self._address.add_controller(self._editing)
        self._reload = icon_button("refresh", "Reload", lambda: self._navigate("stop" if self._browser.get("loading") else "reload"))
        bar = Gtk.Box(spacing=2, margin_start=8, margin_end=8, margin_bottom=8)
        for widget in (self._back, self._address, self._reload):
            bar.append(widget)
        self.append(bar)
        self._chips = Gtk.Box(spacing=6, margin_start=12, margin_end=12, margin_bottom=8)
        self._chips_scroll = Gtk.ScrolledWindow(child=self._chips, vscrollbar_policy=Gtk.PolicyType.NEVER,
                                                hscrollbar_policy=Gtk.PolicyType.EXTERNAL, visible=False)
        self.append(self._chips_scroll)
        self._chips_shown = None
        self.page = Page(views._path, True)
        self.append(self.page)
        self.actions = (icon_button("float", "Floating window", lambda: views.show("float")),
                        icon_button("delete", "End this browser", self._end))

    def update(self, browser):
        self._browser = browser
        self._views.window.panel.set_title(browser.get("title") or "Browser")
        self._back.set_sensitive(browser.get("back", False))
        self._reload.set_child(items.icon("close" if browser.get("loading") else "refresh", 18))
        self._reload.set_tooltip_text("Stop loading" if browser.get("loading") else "Reload")
        if not self._editing.contains_focus():
            self._show_address()
        chips = [(b["id"], self._views._name(b), b["id"] == browser["id"]) for b in self._views.list]
        if chips != self._chips_shown:
            self._chips_shown = chips
            self._chips_scroll.set_visible(len(chips) > 1)
            while child := self._chips.get_first_child():
                self._chips.remove(child)
            for number, name, on in chips:
                chip = Gtk.Button(child=Gtk.Label(label=name, ellipsize=Pango.EllipsizeMode.END, max_width_chars=26),
                                  tooltip_text="Show this agent's browser", css_classes=["chip", *(["on"] if on else [])])
                chip.connect("clicked", self._choose, number)
                self._chips.append(chip)
        self.page.update(browser)

    def _show_address(self):
        if self._browser:
            url = self._browser.get("url", "")
            self._address.set_text("" if url == "about:blank" else url)

    def _choose(self, _, number):
        self._views.shown = number
        self._views._refresh()

    def _navigate(self, how, **more):
        self._views.window.call("browser.navigate", self._failed, browser=self._browser["id"], how=how, **more)

    def _failed(self, _, error):
        if error:
            self._views.window.toast(error)

    def _go(self, entry):
        self._navigate("open", url=entry.get_text())
        self.page.view.grab_focus()

    def _end(self):
        self._views.window.call("browser.close", self._failed, browser=self._browser["id"])


def settings_part(dialog, page):
    from gi.repository import Adw
    group = Adw.PreferencesGroup()
    about = ("Let the agent open, read, click and screenshot web pages to test what it builds. It keeps working while the "
             "window is closed.")
    switch = dialog.switch(group, "Browser tool", about, "browser")
    page.add(group)

    def update(settings):
        available = settings.get("browserAvailable")
        switch.set_sensitive(bool(available))
        switch.set_active(bool(available and settings["browser"]))
        switch.set_subtitle(about if available else "Needs WebKitGTK (package: gir1.2-webkit-6.0). Install it and open the app again.")
    return update


SettingsDialog.parts.append(settings_part)
