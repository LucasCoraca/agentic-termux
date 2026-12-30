"""The scrolling conversation."""
import time

from gi.repository import Adw, GLib, Gtk

from . import items
from .items import VERTICAL

PAGE = 40
WIDTH = 760


class Chat(Gtk.Overlay):
    """Shows items and keeps up with a run: follows the end unless the user scrolled up."""

    def __init__(self, on_try_again, on_rewind, on_message_agent, on_stop_agent):
        super().__init__(vexpand=True)
        self.on_try_again = on_try_again
        self._rewind = on_rewind
        self.on_message_agent = on_message_agent
        self.on_stop_agent = on_stop_agent
        self.on_view = lambda item: None  # A button for a tool call that has something to show: (text, action).
        self.on_prompt = None  # Sends what a button in an answer says.
        self.reply_buttons = []  # Functions that make a button for the row under a reply, given its item.
        self.folder = None
        self.running = False
        self.items = []
        self._views = []  # For self.items[self._from:].
        self._from = 0
        self._dirty = set()
        self._flush_source = 0
        self._flush_cost = 0.0
        self._follow = True

        self._box = Gtk.Box(orientation=VERTICAL, margin_start=16, margin_end=16, margin_top=4, margin_bottom=52)
        self._earlier = Gtk.Button(css_classes=["chip"], halign=Gtk.Align.CENTER, visible=False, margin_bottom=8)
        self._earlier.connect("clicked", lambda *_: self._load_earlier())
        self._box.append(self._earlier)
        # Natural: by default everything inside gets the least height it can have, which cuts tool output short.
        self._port = port = Gtk.Viewport(child=Adw.Clamp(child=self._box, maximum_size=WIDTH, tightening_threshold=WIDTH),
                            vscroll_policy=Gtk.ScrollablePolicy.NATURAL)
        self._scroll = Gtk.ScrolledWindow(hscrollbar_policy=Gtk.PolicyType.NEVER, child=port)
        self.set_child(self._scroll)
        self._adjustment = self._scroll.get_vadjustment()
        self._adjustment.connect("changed", self._grew)
        self._adjustment.connect("value-changed", self._scrolled)

        jump = Gtk.Button(child=items.icon("arrow-down", 20), css_classes=["jump"], tooltip_text="Newest message")
        jump.connect("clicked", lambda *_: self.follow())
        self._jump = Gtk.Revealer(child=jump, transition_type=Gtk.RevealerTransitionType.CROSSFADE, transition_duration=180,
                                  halign=Gtk.Align.CENTER, valign=Gtk.Align.END, margin_bottom=44, can_target=False)
        self.add_overlay(self._jump)

    # ---------------------------------------------------------------- scrolling

    def _grew(self, *_):
        if self._follow:
            self._to_end()
            # Set during a layout, the new position is not drawn until the next one.
            GLib.idle_add(lambda: self._port.queue_allocate() and False)

    def _to_end(self):
        self._adjustment.set_value(self._adjustment.get_upper() - self._adjustment.get_page_size())

    def _scrolled(self, a):
        self._follow = a.get_value() >= a.get_upper() - a.get_page_size() - 24
        self._jump.set_reveal_child(not self._follow)
        self._jump.set_can_target(not self._follow)

    def follow(self):
        self._follow = True
        self._to_end()

    # ---------------------------------------------------------------- items

    def show(self, list_of_items, folder, running):
        self.clear()
        self.folder = folder
        self.running = running
        self.items = list_of_items
        self._from = max(0, len(self.items) - PAGE)
        for item in self.items[self._from:]:
            self._append(item, still=True)
        self._settle(len(self.items) if not running else len(self.items) - 1)
        self._update_earlier()
        self._follow = True
        self._scrolled(self._adjustment)
        self.follow()

    def clear(self):
        for view in self._views:
            self._box.remove(view)
        self.items, self._views, self._from = [], [], 0
        self._dirty.clear()
        self._update_earlier()

    def _append(self, item, still=False):
        view = items.make(item, self)
        view.add_css_class("item")
        if still:
            view.add_css_class("still")
        self._views.append(view)
        self._box.append(view)
        return view

    def _load_earlier(self):
        first = max(0, self._from - PAGE)
        height = self._adjustment.get_upper() - self._adjustment.get_value()
        after = self._earlier
        added = []
        for item in self.items[first:self._from]:
            view = items.make(item, self)
            self._box.insert_child_after(view, after)
            if hasattr(view, "finish"):
                view.finish()
            added.append(view)
            after = view
        self._views[:0] = added
        self._from = first
        self._update_earlier()

        def keep_place(*_):
            self._adjustment.disconnect(handler)
            self._adjustment.set_value(self._adjustment.get_upper() - height)
        self._follow = False
        handler = self._adjustment.connect("changed", keep_place)

    def _update_earlier(self):
        self._earlier.set_visible(self._from > 0)
        self._earlier.set_label(f"Show earlier messages ({self._from})")

    def send_prompt(self, text):
        self.on_prompt(text)

    def is_last(self, view):
        return not self._views or self._views[-1] is view or view not in self._views

    def _view(self, index):
        return self._views[index - self._from] if index >= self._from else None

    def _settle(self, end):
        """Items before `end` are complete."""
        for view in self._views[:max(0, end - self._from)]:
            if hasattr(view, "finish"):
                view.finish()

    def add(self, index, item):
        if index != len(self.items):
            return
        previous = self._views[-1] if self._views else None
        self.items.append(item)
        self._append(item)
        if previous is not None and hasattr(previous, "finish"):
            self._dirty.discard(previous)
            previous.finish()
        if item["type"] == "user":
            self.follow()

    def append_text(self, index, field, text):
        item = self.items[index]
        item[field] = (item.get(field) or "") + text
        view = self._view(index)
        if view is not None:
            self._dirty.add(view)
            if not self._flush_source:
                # At most 30 times a second, and never more than a third of the time.
                delay = max(33, int(self._flush_cost * 2000))
                self._flush_source = GLib.timeout_add(delay, self._flush)

    def _flush(self):
        self._flush_source = 0
        start = time.perf_counter()
        for view in self._dirty:
            view.refresh()
        self._dirty.clear()
        self._flush_cost = time.perf_counter() - start
        return GLib.SOURCE_REMOVE

    def set(self, index, item):
        self.items[index].clear()
        self.items[index].update(item)
        view = self._view(index)
        if view is not None and hasattr(view, "refresh"):
            view.refresh()

    def truncate(self, start):
        del self.items[start:]
        for view in self._views[max(0, start - self._from):]:
            self._dirty.discard(view)
            self._box.remove(view)
        del self._views[max(0, start - self._from):]
        if start < self._from:
            self.show(self.items, self.folder, self.running)

    def set_running(self, running):
        self.running = running
        if not running:
            self._settle(len(self.items))

    def recolor(self):
        for view in self._views:
            if hasattr(view, "recolor"):
                view.recolor()

    def on_rewind(self, view):
        if view in self._views:
            self._rewind(self._from + self._views.index(view))
