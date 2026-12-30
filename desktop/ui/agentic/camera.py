"""Takes a photo with the computer's camera."""
import gi
from gi.repository import Adw, GLib, Gtk

from .items import VERTICAL


class Camera(Adw.Dialog):
    """Shows what the camera sees; `on_photo` gets the JPEG's bytes. The camera is on only while this is open."""

    def __init__(self, on_photo, source="autovideosrc"):
        super().__init__(title="Take a photo", content_width=640, content_height=560)
        self._on_photo = on_photo
        self._pipeline = None
        view = Adw.ToolbarView()
        view.add_top_bar(Adw.HeaderBar())
        self._place = Gtk.Box(orientation=VERTICAL, vexpand=True, hexpand=True)
        self._shutter = Gtk.Button(css_classes=["shutter"], halign=Gtk.Align.CENTER, tooltip_text="Take the photo", margin_top=12,
                                   margin_bottom=16, sensitive=False)
        self._shutter.connect("clicked", lambda *_: self._take())
        box = Gtk.Box(orientation=VERTICAL)
        box.append(self._place)
        box.append(self._shutter)
        view.set_content(box)
        self.set_child(view)
        self.connect("closed", lambda *_: self._stop())
        try:
            self._start(source)
        except (ValueError, ImportError, GLib.Error) as e:
            self._say(f"The camera can't be used: {e}")

    def _say(self, text):
        self._stop()
        while child := self._place.get_first_child():
            self._place.remove(child)
        self._place.append(Gtk.Label(label=text, wrap=True, justify=Gtk.Justification.CENTER, vexpand=True, css_classes=["secondary"],
                                     margin_start=24, margin_end=24))
        self._shutter.set_sensitive(False)

    def _start(self, source):
        gi.require_version("Gst", "1.0")
        from gi.repository import Gst
        Gst.init(None)
        self._gst = Gst
        # The photo is the newest of a few JPEGs a second, so the shutter answers at once.
        self._pipeline = Gst.parse_launch(
            f"{source} ! videoconvert ! tee name=t t. ! queue leaky=downstream max-size-buffers=2 ! videoconvert ! "
            "gtk4paintablesink name=view sync=false t. ! queue leaky=downstream max-size-buffers=1 ! videorate drop-only=true ! "
            "video/x-raw,framerate=[1/1,5/1] ! videoconvert ! jpegenc quality=90 ! "
            "appsink name=photo max-buffers=1 drop=true sync=false")
        picture = Gtk.Picture(paintable=self._pipeline.get_by_name("view").get_property("paintable"), vexpand=True,
                              content_fit=Gtk.ContentFit.CONTAIN)
        self._place.append(picture)
        self._photo = self._pipeline.get_by_name("photo")
        self._photo.set_property("emit-signals", False)
        bus = self._pipeline.get_bus()
        bus.add_signal_watch()
        bus.connect("message::error", lambda _, m: self._say(f"The camera can't be used: {m.parse_error()[0].message}"))
        bus.connect("message::async-done", lambda *_: self._shutter.set_sensitive(True))
        self._pipeline.set_state(Gst.State.PLAYING)

    def _take(self):
        sample = self._photo.emit("try-pull-sample", self._gst.SECOND)
        if not sample:
            return
        buffer = sample.get_buffer()
        data = buffer.extract_dup(0, buffer.get_size())
        self.close()
        self._on_photo(data)

    def _stop(self):
        if self._pipeline:
            self._pipeline.get_bus().remove_signal_watch()
            self._pipeline.set_state(self._gst.State.NULL)
            self._pipeline = None
