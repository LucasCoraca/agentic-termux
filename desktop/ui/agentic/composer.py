"""The floating message box; a question about a tool grows out of its top."""
import json
import os
import time

from gi.repository import Gdk, GdkPixbuf, Gio, GLib, Gtk

from . import items
from .attachments import Strip
from .file_links import extension
from .items import VERTICAL
from .markdown import text_label
from .previews import IMAGES, work

MAX_LINES = 8
MAX_IMAGE_SIDE = 1568


class Composer(Gtk.Box):
    def __init__(self, on_send, on_stop, on_answer):
        super().__init__(orientation=VERTICAL, css_classes=["composer"])
        self._on_send = on_send
        self._on_stop = on_stop
        self._on_answer = on_answer
        self._running = False
        self._question = None
        self.files = []
        self.image_folder = None

        # Forms for questions that are not about allowing a tool: kind -> function(question, answer)
        # that makes the widget. `answer(decision, value)` sends what was entered; "deny" refuses.
        self.question_forms = {}
        self._tool_question = self._make_question()
        self._ask = Gtk.Revealer(child=self._tool_question, transition_duration=200, visible=False)
        self.append(self._ask)
        self._strip = Strip(visible=False, margin_start=10, margin_end=10, margin_top=10, halign=Gtk.Align.START)
        self.append(self._strip)
        self._vision = Gtk.Label(xalign=0, wrap=True, visible=False, margin_start=14, margin_end=14, margin_top=6)
        self._vision_text = "", False
        self.append(self._vision)

        row = Gtk.Box(margin_start=8, margin_end=8, margin_top=8, margin_bottom=8, spacing=4)
        attach = Gtk.MenuButton(child=items.icon("attach", 20), css_classes=["icon"], tooltip_text="Attach files",
                                valign=Gtk.Align.END, menu_model=self._attach_menu(), direction=Gtk.ArrowType.UP)
        row.append(attach)
        self.view = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, accepts_tab=False, top_margin=7, bottom_margin=7,
                                 left_margin=4, right_margin=4)
        self.view.update_property([Gtk.AccessibleProperty.LABEL], ["Message"])
        self.buffer = self.view.get_buffer()
        self.buffer.connect("changed", lambda *_: self._changed())
        keys = Gtk.EventControllerKey(propagation_phase=Gtk.PropagationPhase.CAPTURE)
        keys.connect("key-pressed", self._key)
        self.view.add_controller(keys)
        self.view.connect("paste-clipboard", self._paste)
        scroll = Gtk.ScrolledWindow(child=self.view, hscrollbar_policy=Gtk.PolicyType.NEVER, propagate_natural_height=True,
                                    max_content_height=MAX_LINES * 21 + 14, hexpand=True, valign=Gtk.Align.CENTER)
        overlay = Gtk.Overlay(child=scroll)
        self._placeholder = Gtk.Label(label="Message", xalign=0, margin_start=4, css_classes=["placeholder"], can_target=False,
                                      halign=Gtk.Align.START, valign=Gtk.Align.CENTER)
        overlay.add_overlay(self._placeholder)
        row.append(overlay)
        self.buttons = Gtk.Box(valign=Gtk.Align.END)  # Between the text and the send button: dictation.
        row.append(self.buttons)
        self._send = Gtk.Button(css_classes=["send"], valign=Gtk.Align.END)
        self._send.connect("clicked", lambda *_: self._pressed())
        row.append(self._send)
        self.append(row)

        drop = Gtk.DropTarget.new(Gdk.FileList, Gdk.DragAction.COPY)
        drop.connect("enter", lambda *_: self.add_css_class("drop") or Gdk.DragAction.COPY)
        drop.connect("leave", lambda *_: self.remove_css_class("drop"))
        drop.connect("drop", self._dropped)
        self.add_controller(drop)
        self._state = None
        self._changed()

    # ---------------------------------------------------------------- question

    def _make_question(self):
        box = Gtk.Box(orientation=VERTICAL, margin_start=14, margin_end=14, margin_top=12)
        self._ask_title = Gtk.Label(xalign=0, css_classes=["small", "medium", "secondary"], wrap=True)
        box.append(self._ask_title)
        self._ask_text = text_label(["mono", "ask-command"])
        box.append(Gtk.ScrolledWindow(child=self._ask_text, propagate_natural_height=True, max_content_height=220,
                                      hscrollbar_policy=Gtk.PolicyType.NEVER, margin_top=8, margin_bottom=10))
        buttons = Gtk.Box(spacing=8, homogeneous=True)
        for text, decision, css in (("Deny", "deny", "neutral"), ("Allow once", "allow", "neutral"),
                                    ("Always allow", "always", "primary")):
            button = Gtk.Button(label=text, css_classes=[css])
            button.connect("clicked", lambda _, d=decision: self._answer(d))
            buttons.append(button)
        button.set_tooltip_text("Allow this tool for the rest of this conversation")
        box.append(buttons)
        box.append(Gtk.Box(css_classes=["rule"], margin_top=12))
        return box

    def ask(self, question):
        """Shows what the agent wants to do, or with None takes the question away."""
        self._question = question
        if question and question.get("kind"):
            self._ask.set_child(self.question_forms[question["kind"]](question, self._answer))
            self._ask.set_visible(True)
        elif question:
            self._ask.set_child(self._tool_question)
            title = f"Allow {items.tool_label(question['tool'])}?"
            if question.get("subAgent"):
                title += f" · {question['subAgent']}"
            self._ask_title.set_text(title)
            args = question.get("args") or {}
            if isinstance(args.get("command"), str) and (len(args) == 1 or question["tool"] == "Bash"):
                text = args["command"]
            elif question["tool"] == "write":
                text = f"{args.get('path', '')}\n\n{args.get('content', '')}"
            else:
                text = json.dumps(args, indent=2, ensure_ascii=False)
            self._ask_text.set_text(text)
            self._ask.set_visible(True)
        self._ask.set_reveal_child(bool(question))
        if not question:
            GLib.timeout_add(220, lambda: self._ask.set_visible(bool(self._question)))

    def _answer(self, decision, value=None):
        if self._question:
            question = self._question
            self.ask(None)
            self._on_answer(question["request"], decision, value)
            self.view.grab_focus()

    # ---------------------------------------------------------------- text

    @property
    def text(self):
        return self.buffer.get_text(*self.buffer.get_bounds(), False)

    def set(self, text, files=()):
        self.buffer.set_text(text)
        self.files = list(files)
        self._show_files()

    def set_running(self, running):
        self._running = running
        self._changed()

    def _changed(self):
        self._placeholder.set_visible(self.buffer.get_char_count() == 0)
        ready = bool(self.text.strip() or self.files)
        state = "ready" if ready else "stop" if self._running else ""
        if state != self._state:
            self._state = state
            self._send.set_css_classes(["send", state] if state else ["send"])
            self._send.set_child(items.icon("stop" if state == "stop" else "send", 18))
            self._send.set_sensitive(bool(state))
            self._send.set_tooltip_text({"stop": "Stop", "ready": "Send to the agent while it works" if self._running else "Send"}.get(state))

    def _pressed(self):
        if self._state == "stop":
            self._on_stop()
        elif self._state == "ready":
            text, files = self.text.strip(), self.files
            self.set("")
            self._on_send(text, files)

    def _key(self, _, key, code, state):
        if key in (Gdk.KEY_Return, Gdk.KEY_KP_Enter) and not state & (Gdk.ModifierType.SHIFT_MASK | Gdk.ModifierType.CONTROL_MASK):
            if self.view.im_context_filter_keypress(_.get_current_event()):
                return True  # Enter chose a word in the input method.
            if self._state == "ready":
                self._pressed()
            return True
        return False

    # ---------------------------------------------------------------- files

    def add_files(self, paths):
        self.files += [p for p in paths if p and p not in self.files]
        self._show_files()

    def _show_files(self):
        self._strip.show_files(self.files, self._remove)
        self._strip.set_visible(bool(self.files))
        self._show_vision()
        self._changed()

    def _remove(self, path):
        self.files.remove(path)
        self._show_files()

    def attach(self, paths):
        """Adds files; large pictures are made smaller first, off this thread."""
        work(lambda: [self._import(p) for p in paths], lambda done, error: self.add_files(paths if error else done))

    def set_vision(self, model, sees, sure):
        """What becomes of pictures with this model, said under them before they are sent."""
        model = model or "This model"
        self._vision_text = (f"{model} can see the images." if sees and sure else
                             f"Not sure whether {model.replace('This model', 'this model')} can see images; they will be sent anyway." if sees else
                             f"{model} has no image input: images are only shared as files. Pick a vision model to let it "
                             "see them."), not sees
        self._show_vision()

    def _show_vision(self):
        text, warn = self._vision_text
        self._vision.set_visible(bool(text) and any(extension(p) in IMAGES for p in self.files))
        self._vision.set_text(text)
        self._vision.set_css_classes(["tiny", "warning-text" if warn else "tertiary"])

    def insert(self, text):
        """Adds text at the cursor, with spaces around it."""
        at = self.buffer.get_iter_at_mark(self.buffer.get_insert())
        before = at.copy()
        space = " " if before.backward_char() and not before.get_char().isspace() else ""
        self.buffer.insert_at_cursor(f"{space}{text} ")
        self.view.grab_focus()

    def _attach_menu(self):
        actions = Gio.SimpleActionGroup()
        menu = Gio.Menu()
        for text, name, action in (("Files…", "files", self._pick), ("Pictures…", "pictures", lambda: self._pick(True)),
                                   ("Take a photo…", "camera", self._take_photo)):
            entry = Gio.SimpleAction.new(name, None)
            entry.connect("activate", lambda *_, f=action: f())
            actions.add_action(entry)
            menu.append(text, "attach." + name)
        self.insert_action_group("attach", actions)
        return menu

    def _pick(self, pictures=False):
        def done(dialog, result):
            try:
                self.attach([f.get_path() for f in dialog.open_multiple_finish(result) if f.get_path()])
            except GLib.Error:
                pass  # Closed without choosing.
        dialog = Gtk.FileDialog(title="Attach pictures" if pictures else "Attach files")
        if pictures:
            only = Gtk.FileFilter(name="Pictures")
            only.add_pixbuf_formats()
            dialog.set_default_filter(only)
        dialog.open_multiple(self.get_root(), None, done)

    def _take_photo(self):
        from .camera import Camera

        def taken(data):
            path = self._new_image(".jpg")
            with open(path, "wb") as file:
                file.write(data)
            self.attach([path])
        Camera(taken).present(self.get_root())

    def _dropped(self, _, files, x, y):
        self.remove_css_class("drop")
        self.attach([f.get_path() for f in files.get_files() if f.get_path()])
        return True

    def _paste(self, view):
        clipboard = view.get_clipboard()
        # Other programs offer types such as image/png: this adds what GTK can turn them into.
        formats = clipboard.get_formats().union_deserialize_gtypes()
        if formats.contain_gtype(Gdk.FileList):
            view.stop_emission_by_name("paste-clipboard")
            clipboard.read_value_async(Gdk.FileList, GLib.PRIORITY_DEFAULT, None, lambda c, r: self.attach(
                [f.get_path() for f in c.read_value_finish(r).get_files() if f.get_path()]))
        elif formats.contain_gtype(Gdk.Texture) and not formats.contain_gtype(str):
            view.stop_emission_by_name("paste-clipboard")

            def got(c, result):
                texture = c.read_texture_finish(result)
                path = self._new_image(".png")
                texture.save_to_png(path)
                self.attach([path])
            clipboard.read_texture_async(None, got)

    def _new_image(self, extension):
        os.makedirs(self.image_folder, exist_ok=True)
        return os.path.join(self.image_folder, f"image-{time.time_ns()}{extension}")

    def _import(self, path):
        """Large pictures get a smaller copy: models scale them down anyway, after a slow upload.
        So do kinds that models do not take, such as HEIC."""
        if extension(path) not in IMAGES:
            return path
        kind, width, height = GdkPixbuf.Pixbuf.get_file_info(path)
        if not kind or max(width, height) <= MAX_IMAGE_SIDE and path.lower().endswith(items.IMAGES):
            return path
        try:
            side = min(MAX_IMAGE_SIDE, max(width, height))
            small = GdkPixbuf.Pixbuf.new_from_file_at_size(path, side, side).apply_embedded_orientation()
            if small.get_has_alpha():  # JPEG has no transparency.
                copy = self._new_image(".png")
                small.savev(copy, "png", [], [])
            else:
                copy = self._new_image(".jpg")
                small.savev(copy, "jpeg", ["quality"], ["88"])
            return copy
        except GLib.Error:
            return path
