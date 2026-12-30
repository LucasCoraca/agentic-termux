"""Dictation and reading aloud: the microphone in the message box, the speaker under replies, and their settings.

The models run in voice_worker.py, a process that is started when there is something to say or hear and ends
soon after. Nothing is downloaded before the user agrees, and the microphone is only open while its button is on.
"""
import json
import os
import subprocess
import sys
import threading
from pathlib import Path

from gi.repository import Adw, Gio, GLib, Graphene, Gsk, Gtk

from . import items, voice_text
from .voice_store import DICTATION, VOICES, Store, find

WORKER = Path(__file__).with_name("voice_worker.py")
IDLE_SECONDS = 40  # Then the process ends and gives its memory back.
SPEEDS = (0.8, 0.9, 1.0, 1.1, 1.25, 1.5)
WHISPER_LANGUAGES = (
    ("", "Auto-detect"), ("en", "English"), ("pt", "Português"), ("es", "Español"), ("fr", "Français"), ("it", "Italiano"),
    ("de", "Deutsch"), ("nl", "Nederlands"), ("pl", "Polski"), ("ru", "Русский"), ("uk", "Українська"), ("tr", "Türkçe"),
    ("ar", "العربية"), ("hi", "हिन्दी"), ("ja", "日本語"), ("ko", "한국어"), ("zh", "中文"))
DEFAULTS = {"voiceModel": VOICES[0].id, "language": "auto", "voices": {}, "speed": 1.0, "readAloud": False,
            "dictationModel": DICTATION[0].id, "dictationLanguage": ""}


def megabytes(size):
    return f"{round(size / 1e6)} MB"


class Mic(Gtk.Button):
    """The microphone button. A ring around it grows with what it hears."""

    def __init__(self, action):
        super().__init__(valign=Gtk.Align.CENTER, margin_end=3)
        self.connect("clicked", lambda *_: action())
        self._level = self._shown = 0.0
        self._tick = 0
        self.set_state("off")

    def set_state(self, state):
        icon, css, tooltip = {"off": ("mic", [], "Dictate"), "listening": ("stop", ["listening"], "Stop dictation"),
                              "finishing": ("mic", ["busy"], "Transcribing… Click to cancel")}[state]
        self.set_child(items.icon(icon, 18))
        self.set_css_classes(["icon", "mic", *css])
        self.set_tooltip_text(tooltip)
        self._level = self._shown = 0.0
        if state == "listening" and not self._tick:
            self._tick = self.add_tick_callback(self._follow)
        elif state != "listening" and self._tick:
            self.remove_tick_callback(self._tick)
            self._tick = 0

    def set_level(self, level):
        self._level = level

    def _follow(self, *_):
        if abs(self._level - self._shown) > .01:
            self._shown += (self._level - self._shown) * .3
            self.queue_draw()
        return GLib.SOURCE_CONTINUE

    def do_snapshot(self, snapshot):
        if self._shown > .02:
            ring = 6 * self._shown
            side = min(self.get_width(), self.get_height()) + 2 * ring
            circle = Gsk.RoundedRect()
            circle.init_from_rect(Graphene.Rect().init((self.get_width() - side) / 2, (self.get_height() - side) / 2, side, side), side / 2)
            color = self.get_parent().get_color()
            color.alpha *= .25
            snapshot.push_rounded_clip(circle)  # On the button itself, of the same color, it does not show.
            snapshot.append_color(color, circle.bounds)
            snapshot.pop()
        Gtk.Button.do_snapshot(self, snapshot)


class Voice:
    """All of it, for one window."""
    current = None

    def __init__(self, window):
        Voice.current = self
        self.window = window
        data = os.environ.get("XDG_DATA_HOME") or os.path.expanduser("~/.local/share")
        folder = Path(data, "agentic-desktop", "voice")
        self.store = Store(folder, self._store_changed)
        self._file = folder / "settings.json"
        self.settings = dict(DEFAULTS)
        try:
            saved = json.loads(self._file.read_text())
            self.settings.update({k: v for k, v in saved.items() if k in DEFAULTS and type(v) is type(DEFAULTS[k])})
        except (OSError, ValueError, AttributeError):
            pass
        self.listeners = []  # Called when a download moves on or a setting changes.
        self._store_told = False
        self._fetching = None

        self._worker = None
        self._idle_source = 0
        self._generation = 0
        self.speaking = False
        self._item = None  # The reply being read, and its button.
        self._button = None
        self._feeder = None  # For the reply that is streaming in.

        self.dictation = "off"
        self._session = 0
        self._said = None  # The status line, when it is ours.
        self._placeholder = window.composer._placeholder
        self.mic = Mic(self.dictate)
        window.composer.buttons.append(self.mic)
        window.chat.reply_buttons.append(self._speaker)
        for event, handler in (("item.append", self._appended), ("item.add", self._added), ("finished", self._finished),
                               ("item.truncate", self._truncated)):
            window.event_handlers.setdefault(event, []).append(handler)
        self._read_action = Gio.SimpleAction.new_stateful("read-aloud", None, GLib.Variant("b", self.settings["readAloud"]))
        self._read_action.connect("activate", lambda *_: self.set_read_aloud(not self.settings["readAloud"]))
        window.add_action(self._read_action)
        quiet = Gio.SimpleAction.new("quiet", None)
        quiet.connect("activate", lambda *_: self.quiet())
        window.add_action(quiet)
        window.connect("close-request", self._closed)

    def add_to_menu(self, menu):
        menu.append("Read replies aloud", "win.read-aloud")
        if self.speaking:
            menu.append("Stop speaking", "win.quiet")

    def _closed(self, *_):
        self.store.cancel()
        self._end_worker()
        return False

    # ---------------------------------------------------------------- settings and downloads

    def set(self, **values):
        self.settings.update(values)
        self._file.parent.mkdir(parents=True, exist_ok=True)
        new = self._file.with_suffix(".new")
        new.write_text(json.dumps(self.settings, indent=1, ensure_ascii=False))
        new.replace(self._file)
        self._tell()

    def _tell(self):
        for listener in list(self.listeners):
            listener()

    def set_read_aloud(self, on):
        self.set(readAloud=on)
        self._read_action.set_state(GLib.Variant("b", on))
        if not on:
            self.quiet()
        elif not self.store.installed(self.voice_model):
            self.offer(self.voice_model)

    @property
    def voice_model(self):
        return find(VOICES, self.settings["voiceModel"])

    @property
    def dictation_model(self):
        return find(DICTATION, self.settings["dictationModel"])

    def _store_changed(self):
        """From the download's thread, often."""
        if not self._store_told:
            self._store_told = True
            GLib.timeout_add(100, self._store_news)

    def _store_news(self):
        self._store_told = False
        store = self.store
        if store.downloading:
            self._fetching = store.downloading
        elif self._fetching:
            model, self._fetching = self._fetching, None
            if store.error:
                self.window.toast(store.error)
            elif store.installed(model):
                key, chosen = ("voiceModel", self.voice_model) if model.kind == "tts" else ("dictationModel", self.dictation_model)
                if not store.installed(chosen):
                    self.set(**{key: model.id})
                self.window.toast("Replies can be read aloud now" if model.kind == "tts" else "Dictation is ready: click the microphone")
        self._show_status()
        self._tell()
        return GLib.SOURCE_REMOVE

    def progress(self):
        if self.store.installing:
            return "Installing…"
        return f"Downloading {self.store.done * 100 // max(1, self.store.total)}%"

    def use(self, model):
        self.set(**{"voiceModel" if model.kind == "tts" else "dictationModel": model.id})

    def delete(self, model):
        self.quiet()
        self._forget()
        self._end_worker()
        self.store.delete(model)

    def offer(self, model):
        """Asks before anything is downloaded."""
        if not self.store.supported():
            self.window.toast("Speech does not run on this kind of processor")
            return
        if self.store.downloading:
            self.window.toast(self.progress())
            return
        speech = model.kind == "tts"
        size = megabytes(self.store.missing_bytes(model))
        dialog = Adw.AlertDialog(
            heading="Set up reading aloud" if speech else "Set up dictation",
            body=(f"Replies are read by Kokoro on this computer; their text goes nowhere else. Download it ({size}) now?" if speech else
                  "Dictation runs Whisper on this computer; your voice never leaves it. "
                  f"Download {model.title} ({size}) now? Other models are in Settings → Dictation."),
            default_response="download", close_response="cancel")
        for response, label in (("cancel", "Cancel"), ("settings", "Settings"), ("download", "Download")):
            dialog.add_response(response, label)
        dialog.set_response_appearance("download", Adw.ResponseAppearance.SUGGESTED)

        def answered(_, response):
            if response == "download":
                self.store.download(model)
            elif response == "settings":
                self.window.show_settings()
        dialog.connect("response", answered)
        dialog.present(self.window._dialog or self.window)

    # ---------------------------------------------------------------- the process

    def _send(self, **job):
        if self._idle_source:
            GLib.source_remove(self._idle_source)
            self._idle_source = 0
        if not self._worker:
            self._worker = subprocess.Popen([sys.executable, "-I", str(WORKER)], text=True,
                                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            threading.Thread(target=self._listen, args=(self._worker,), daemon=True).start()
        try:
            self._worker.stdin.write(json.dumps(job) + "\n")
            self._worker.stdin.flush()
        except OSError:
            pass  # It died: _listen says so.
        self._rest()

    def _listen(self, worker):
        for line in worker.stdout:
            GLib.idle_add(self._heard, worker, json.loads(line))
        worker.wait()
        GLib.idle_add(self._heard, worker, {"event": "ended"})

    def _rest(self):
        """Counts down to the end of the process while it has nothing to do."""
        if self._idle_source:
            GLib.source_remove(self._idle_source)
            self._idle_source = 0
        if self._worker and not self.speaking and self.dictation == "off":
            self._idle_source = GLib.timeout_add_seconds(IDLE_SECONDS, self._idle)

    def _idle(self):
        if self.settings["readAloud"] and self.window._running:
            return GLib.SOURCE_CONTINUE  # The reply it was started for is still being written.
        self._idle_source = 0
        self._end_worker()
        return GLib.SOURCE_REMOVE

    def _end_worker(self):
        worker, self._worker = self._worker, None
        if self._idle_source:
            GLib.source_remove(self._idle_source)
            self._idle_source = 0
        if worker:
            try:
                worker.stdin.close()  # Which ends it.
            except OSError:
                pass

    def _heard(self, worker, e):
        if worker is not self._worker:
            return GLib.SOURCE_REMOVE
        kind = e["event"]
        if kind == "level":
            self.mic.set_level(e["value"])
        elif kind == "text":
            if e["session"] == self._session:
                self.window.composer.insert(e["text"])
        elif kind == "closed":
            if e["session"] == self._session and self.dictation == "listening":
                self._set_dictation("finishing")  # The microphone was unplugged.
        elif kind == "heard":
            if e["session"] == self._session:
                self._set_dictation("off")
        elif kind == "spoken":
            if e["gen"] == self._generation:
                self._set_speaking(False)
        elif kind == "loading":
            self._show_status(("Loading voice…" if e["what"] == "voice" else "Loading Whisper…") if e["on"] else None)
        elif kind == "error":
            self.window.toast(e["text"])
        elif kind == "ended":
            self._end_worker()
            if self.speaking or self.dictation != "off":
                self.window.toast("The speech process ended unexpectedly. There may be too little free memory for this model")
            self._set_speaking(False)
            self._set_dictation("off")
        return GLib.SOURCE_REMOVE

    def _show_status(self, text=None):
        """In the line above the message box, unless the agent is using it."""
        if not text:
            text = (self.progress().replace("Downloading", "Downloading dictation model" if self.store.downloading.kind == "stt"
                                            else "Downloading voice") if self.store.downloading else
                    {"listening": "Listening… click the microphone again when you’re done", "finishing": "Transcribing…"}.get(self.dictation))
        if not self.window._running and (text or self._said):
            self.window._show_status(text or "")
        self._said = text

    # ---------------------------------------------------------------- dictation

    def dictate(self):
        """The microphone button."""
        if self.dictation == "listening":
            self._send(do="enough")
            self._set_dictation("finishing")
        elif self.dictation == "finishing":
            self._forget()
        elif not self.store.installed(self.dictation_model):
            self.offer(self.dictation_model)
        else:
            self.quiet()
            model = self.dictation_model
            tokens, encoder, decoder = (str(self.store.folder(model) / name) for name in model.files)
            self._session += 1
            self._set_dictation("listening")
            self._send(do="listen", session=self._session, stt={
                "runtime": str(self.store.runtime), "vad": str(self.store.vad), "tokens": tokens, "encoder": encoder,
                "decoder": decoder, "language": self.settings["dictationLanguage"]})
            self.window.composer.view.grab_focus()

    def _forget(self):
        if self.dictation != "off":
            self._session += 1
            self._send(do="forget")
            self._set_dictation("off")

    def _set_dictation(self, state):
        if state != self.dictation:
            self.dictation = state
            self.mic.set_state(state)
            self._placeholder.set_text({"listening": "Listening…", "finishing": "Transcribing…"}.get(state, "Message"))
            self._show_status()
            self._rest()

    # ---------------------------------------------------------------- reading aloud

    def _speaker(self, item):
        """The button under a reply."""
        button = Gtk.Button(css_classes=["icon", "small-icon"])
        button.connect("clicked", lambda *_: self._clicked(button, item))
        if item is self._item:
            self._button = button
        self._show_button(button, self.speaking and item is self._item)
        return button

    @staticmethod
    def _show_button(button, speaking):
        button.set_icon_name("oc-stop-symbolic" if speaking else "oc-speak-symbolic")
        button.set_tooltip_text("Stop speaking" if speaking else "Read aloud")
        (button.add_css_class if speaking else button.remove_css_class)("busy")

    def _clicked(self, button, item):
        if self.speaking and item is self._item:
            self.quiet()
        elif not self.store.installed(self.voice_model):
            self.offer(self.voice_model)
        else:
            self.quiet()
            if self.dictation == "listening":
                self.dictate()  # It would write down the voice.
            self._item, self._button = item, button
            self._feeder = self._new_feeder()
            self._feeder.feed(item.get("content") or "")
            self._feeder.finish()
            self._feeder = None

    def _new_feeder(self):
        return voice_text.Feeder(self.say, self.settings["language"])

    def say(self, text, language, voice=None):
        if not voice_text.has_words(text):
            return
        model = self.voice_model
        default = voice_text.LANGUAGES[language][1]
        voice = voice or self.settings["voices"].get(language, default)
        if voice_text.voice_number(voice) < 0:
            voice = default
        tts = self._tts(model)
        first = not self.speaking
        self._set_speaking(True)
        for chunk in voice_text.chunks(text, first):
            self._send(do="say", gen=self._generation, text=chunk, language=language, voice=voice_text.espeak_voice(language, voice),
                       sid=voice_text.voice_number(voice), speed=self.settings["speed"], tts=tts)

    def _tts(self, model):
        return {"runtime": str(self.store.runtime), "folder": str(self.store.folder(model)), "file": model.file}

    def preview(self, language, voice=None):
        """Lets a voice introduce itself."""
        if self.store.installed(self.voice_model) and self.dictation == "off":
            self.quiet()
            self.say(voice_text.LANGUAGES[language][2], language, voice)

    def quiet(self):
        """Stops at once."""
        self._feeder = None
        if self.speaking:
            self._generation += 1
            self._set_speaking(False)
            self._send(do="quiet", gen=self._generation)

    def _set_speaking(self, on):
        self.speaking = on
        if self._button:
            self._show_button(self._button, on)
        if not on and not self._feeder:
            self._item = self._button = None
        self._rest()

    def sending(self):
        """A message goes out: the last reply is over, and the voice gets ready for the next one."""
        self.quiet()
        if self._reads():
            self._send(do="prepare", tts=self._tts(self.voice_model))

    def _reads(self):
        return self.settings["readAloud"] and self.dictation != "listening" and self.store.installed(self.voice_model)

    def _shown(self, e):
        return e.get("conversation") == self.window.current and not self.window._opening

    def _appended(self, e):
        if e["field"] != "content" or not self._shown(e) or e["index"] >= len(self.window.chat.items):
            return
        item = self.window.chat.items[e["index"]]
        # Only from the start of a reply; one that was silenced stays silent.
        if not item.get("content") and self._reads():
            self._end_feeding()
            self._feeder = self._new_feeder()
            if self._button:
                self._show_button(self._button, False)
            self._item, self._button = item, None
        if self._feeder and item is self._item:
            self._feeder.feed(e["text"])

    def _end_feeding(self):
        feeder, self._feeder = self._feeder, None
        if feeder:
            feeder.finish()

    def _added(self, e):
        if self._shown(e):
            self._end_feeding()

    _finished = _added

    def _truncated(self, e):
        if self._shown(e):
            self.quiet()  # What it was reading is gone.


# ---------------------------------------------------------------- settings


def part(dialog, page):
    """The groups "Voice" and "Dictation" of the settings."""
    voice = Voice.current
    settings = voice.settings
    updates = []

    def combo(group, title, names, selected, chosen, subtitle=""):
        row = Adw.ComboRow(title=title, subtitle=subtitle, model=Gtk.StringList.new(names), selected=selected)
        row.connect("notify::selected", lambda r, _: chosen(r.get_selected()))
        group.add(row)
        return row

    def model_row(group, title, models, key, about):
        row = dialog.link(title, "", lambda: _open_models(dialog, voice, title, models, key, about))
        group.add(row)

        def update():
            model = find(models, settings[key])
            if voice.store.downloading in models:
                state = voice.progress()
            else:
                state = "Ready" if voice.store.installed(model) else "Not downloaded"
            row.set_subtitle(f"{model.title} · {state}")
        updates.append(update)

    speech = Adw.PreferencesGroup(title="Voice")
    model_row(speech, "Voice model", VOICES, "voiceModel",
              "Kokoro reads replies on this computer; their text goes nowhere else. Models come from the sherpa-onnx project on GitHub.")
    codes = ["auto", *voice_text.LANGUAGES]
    combo(speech, "Language", ["Auto-detect from the reply"] + [v[0] for v in voice_text.LANGUAGES.values()],
          codes.index(settings["language"]) if settings["language"] in codes else 0, lambda i: voice.set(language=codes[i]))
    speech.add(dialog.link("Voices", "One for each language", lambda: _open_voices(dialog, voice)))

    def set_speed(i):
        voice.set(speed=SPEEDS[i])
        voice.preview("en" if settings["language"] == "auto" else settings["language"])
    combo(speech, "Speed", [f"{s:g}×" for s in SPEEDS], SPEEDS.index(settings["speed"]) if settings["speed"] in SPEEDS else 2, set_speed)
    read = Adw.SwitchRow(title="Read replies aloud", subtitle="Speaks replies while they are being written")
    read.connect("notify::active", lambda r, _: r.get_active() != settings["readAloud"] and voice.set_read_aloud(r.get_active()))
    updates.append(lambda: read.set_active(settings["readAloud"]))
    speech.add(read)
    page.add(speech)

    dictation = Adw.PreferencesGroup(title="Dictation")
    model_row(dictation, "Speech model", DICTATION, "dictationModel",
              "Whisper writes down what you say on this computer; your voice never leaves it. Models come from Hugging Face.")
    codes_heard = [code for code, _ in WHISPER_LANGUAGES]
    combo(dictation, "Language", [name for _, name in WHISPER_LANGUAGES],
          codes_heard.index(settings["dictationLanguage"]) if settings["dictationLanguage"] in codes_heard else 0,
          lambda i: voice.set(dictationLanguage=codes_heard[i]))
    page.add(dictation)

    def update():
        for u in updates:
            u()
    voice.listeners.append(update)
    dialog.connect("closed", lambda *_: voice.listeners.remove(update))
    update()
    return lambda _: None


def _open_voices(dialog, voice):
    page, view = dialog.subpage("Voices")
    content = Adw.PreferencesPage()
    group = Adw.PreferencesGroup(description="Choosing one plays a sample." if voice.store.installed(voice.voice_model)
                                 else "Samples play once the voice model is downloaded.")
    for code, (name, default, _) in voice_text.LANGUAGES.items():
        ids = [v[0] for v in voice_text.VOICES if v[2] == code]
        now = voice.settings["voices"].get(code, default)
        # espeak-ng has no readings for them; it is the same on Android.
        row = Adw.ComboRow(title=name, subtitle="Reads kana only: kanji come out wrong" if code == "ja" else "", model=Gtk.StringList.new([voice_text.voice_label(v) for v in ids]),
                           selected=ids.index(now if now in ids else default))

        def chosen(row, _, code=code, ids=ids):
            picked = ids[row.get_selected()]
            voice.set(voices={**voice.settings["voices"], code: picked})
            voice.preview(code, picked)
        row.connect("notify::selected", chosen)
        group.add(row)
    content.add(group)
    view.set_content(content)
    page.connect("hidden", lambda *_: voice.quiet())
    dialog.push_subpage(page)


def _open_models(dialog, voice, title, models, key, about):
    page, view = dialog.subpage(title)
    content = Adw.PreferencesPage()
    group = Adw.PreferencesGroup(description=about)
    store = voice.store
    updates = [_model_row(voice, group, model, key, model is models[0]) for model in models]
    content.add(group)
    view.set_content(content)

    def update():
        for u in updates:
            u()
    voice.listeners.append(update)
    page.connect("hidden", lambda *_: update in voice.listeners and voice.listeners.remove(update))
    if not store.supported():
        group.set_description("Speech does not run on this kind of processor.")
        group.set_sensitive(False)
    update()
    dialog.push_subpage(page)


def _model_row(voice, group, model, key, recommended):
    store = voice.store
    row = Adw.ActionRow(title=model.title + (" (recommended)" if recommended else ""), subtitle_lines=3)
    check = Gtk.Image(icon_name="object-select-symbolic")
    row.add_prefix(check)
    group.add(row)
    suffix = []
    shown = [None]

    def button(action, label=None, icon=None, tooltip=None, css=()):
        b = Gtk.Button(valign=Gtk.Align.CENTER, css_classes=list(css), tooltip_text=tooltip)
        b.set_icon_name(icon) if icon else b.set_label(label)
        b.connect("clicked", lambda *_: action())
        row.add_suffix(b)
        suffix.append(b)

    def update():
        used = voice.settings[key] == model.id
        mine = store.downloading is model
        ready = store.installed(model)
        check.set_opacity(1 if used and ready else 0)
        row.set_subtitle(model.description + (f" · {voice.progress()}" if mine else " · Ready" if ready else ""))
        state = mine, ready, used, bool(store.downloading)
        if state == shown[0]:
            return
        shown[0] = state
        while suffix:
            row.remove(suffix.pop())
        if mine:
            button(store.cancel, "Cancel")
        elif ready:
            if not used:
                button(lambda: voice.use(model), "Use")
            button(lambda: voice.delete(model), icon="user-trash-symbolic", tooltip="Delete the download", css=["flat"])
        else:
            button(lambda: store.download(model), f"Download {megabytes(store.missing_bytes(model))}")
            suffix[-1].set_sensitive(not store.downloading)
    return update
