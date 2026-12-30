"""What the agent can do with the desktop besides running commands: clipboard, volume, screenshots and so on.
One JSON request on standard input, one JSON answer on standard output."""
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import urllib.parse
from pathlib import Path

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402


class Problem(Exception):
    pass


def run(*command, **options):
    if not shutil.which(command[0]):
        raise Problem(f"this needs the program {command[0]}, which is not installed")
    done = subprocess.run(command, capture_output=True, text=True, timeout=20, **options)
    if done.returncode:
        raise Problem((done.stderr or done.stdout).strip() or f"{command[0]} failed")
    return done.stdout.strip()


def call(bus, name, path, interface, method, args=None, answer=None):
    kind = Gio.BusType.SYSTEM if bus == "system" else Gio.BusType.SESSION
    return Gio.bus_get_sync(kind, None).call_sync(name, path, interface, method, args, answer, Gio.DBusCallFlags.NONE, 20_000, None).unpack()


# ---- clipboard

def clipboard(request):
    """Through X11, which GNOME keeps in step: under Wayland only the window in front may look at the clipboard."""
    if not os.environ.get("DISPLAY"):
        raise Problem("the clipboard cannot be reached from here")
    os.environ["GDK_BACKEND"] = "x11"
    gi.require_version("Gdk", "4.0")
    gi.require_version("Gtk", "4.0")
    from gi.repository import Gdk, Gtk
    if not Gtk.init_check():
        raise Problem("the clipboard cannot be reached from here")
    board = Gdk.Display.get_default().get_clipboard()
    loop = GLib.MainLoop()
    if "text" not in request:
        got = {}

        def done(_, result):
            try:
                got["text"] = board.read_text_finish(result)
            except GLib.Error:
                got["text"] = None
            loop.quit()
        board.read_text_async(None, done)
        GLib.timeout_add_seconds(5, loop.quit)
        loop.run()
        text = got.get("text")
        return "The clipboard holds no text." if not text else "Clipboard:\n" + text[:20_000]
    # Whoever fills the clipboard has to stay until something else is copied: a process of its own.
    holder = subprocess.Popen([sys.executable, "-I", "-c", HOLD], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, text=True, start_new_session=True)
    holder.stdin.write(request["text"])
    holder.stdin.close()
    if holder.stdout.readline().strip() != "ready":
        raise Problem("the clipboard was not changed")
    return "Copied."


HOLD = """
import os, sys, gi
gi.require_version("Gtk", "4.0")
from gi.repository import Gdk, GLib, Gtk
Gtk.init()
board = Gdk.Display.get_default().get_clipboard()
board.set(sys.stdin.read())
loop = GLib.MainLoop()
board.connect("changed", lambda *_: board.is_local() or loop.quit())
def ready():
    print("ready", flush=True)
    os.dup2(os.open(os.devnull, os.O_WRONLY), 1)
GLib.timeout_add(150, ready)
loop.run()
"""


# ---- the rest

def notify(request):
    # It stays for as long as the notification does.
    helper = subprocess.Popen([sys.executable, "-I", str(Path(__file__).with_name("notify.py"))], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, start_new_session=True)
    helper.stdin.write(json.dumps({"title": request.get("title") or "Agent", "text": request.get("text", "")}))
    helper.stdin.close()
    if helper.stdout.readline().strip() != "ok":
        raise Problem("the desktop did not take the notification")
    return "Shown."


def open_it(request):
    target = request.get("target", "")
    if not re.match(r"[a-zA-Z][a-zA-Z0-9+.-]+:", target):
        path = Path(request["folder"], os.path.expanduser(target))
        if not path.exists():
            raise Problem(f"there is no file {path}")
        target = path.resolve().as_uri()
    Gio.AppInfo.launch_default_for_uri(target, None)
    return f"Opened {target} in its usual program."


def battery(_):
    parts = []
    for supply in sorted(Path("/sys/class/power_supply").glob("*")):
        def read(name):
            try:
                return (supply / name).read_text().strip()
            except OSError:
                return ""
        if read("type") == "Battery" and read("scope") != "Device" and read("capacity"):
            parts.append(f"{supply.name}: {read('capacity')}%, {read('status').lower()}")
    return "\n".join(parts) or "This computer has no battery."


def percent(request):
    return max(0, min(100, int(request["value"])))


def volume(request):
    target = "@DEFAULT_AUDIO_SINK@"
    if "value" in request:
        run("wpctl", "set-volume", target, f"{percent(request)}%")
    if "mute" in request:
        run("wpctl", "set-mute", target, "1" if request["mute"] else "0")
    state = run("wpctl", "get-volume", target)
    level = re.search(r"[\d.]+", state)
    return f"Volume: {round(float(level[0]) * 100)}%" + (", muted" if "MUTED" in state else "")


def brightness(request):
    lights = sorted(Path("/sys/class/backlight").glob("*"))
    if not lights:
        raise Problem("no screen here has a brightness that can be set (external ones have their own buttons)")
    light = lights[0]
    most = int((light / "max_brightness").read_text())
    if "value" in request:
        level = max(1, round(most * percent(request) / 100))  # Never all dark.
        call("system", "org.freedesktop.login1", "/org/freedesktop/login1/session/auto", "org.freedesktop.login1.Session",
             "SetBrightness", GLib.Variant("(ssu)", ("backlight", light.name, level)))
    return f"Brightness: {round(int((light / 'brightness').read_text()) * 100 / most)}%"


def media(request):
    names = [n for n in call("session", "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "ListNames")[0]
             if n.startswith("org.mpris.MediaPlayer2.")]
    players = []
    for name in names:
        state = call("session", name, "/org/mpris/MediaPlayer2", "org.freedesktop.DBus.Properties", "GetAll",
                     GLib.Variant("(s)", ("org.mpris.MediaPlayer2.Player",)))[0]
        players.append((name, state))
    if not players:
        return "Nothing that plays music or video is open."
    name, state = next((p for p in players if p[1].get("PlaybackStatus") == "Playing"), players[0])
    command = request.get("command", "status")
    methods = {"play": "Play", "pause": "Pause", "play_pause": "PlayPause", "next": "Next", "previous": "Previous", "stop": "Stop"}
    if command in methods:
        call("session", name, "/org/mpris/MediaPlayer2", "org.mpris.MediaPlayer2.Player", methods[command])
        return f"Done: {command} in {name.split('.')[3]}."
    out = []
    for name, state in players:
        about = state.get("Metadata", {})
        title = " - ".join(filter(None, (", ".join(about.get("xesam:artist", [])), about.get("xesam:title", ""))))
        out.append(f"{name.split('.')[3]}: {state.get('PlaybackStatus', 'Stopped').lower()}" + (f", {title}" if title else ""))
    return "\n".join(out)


def screenshot(request):
    """Asks the desktop, which asks the user the first time."""
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    loop = GLib.MainLoop()
    got = {}

    def answered(_, __, ___, ____, _____, parameters):
        got["code"], got["values"] = parameters.unpack()
        loop.quit()
    token = f"agent{os.getpid()}"
    path = f"/org/freedesktop/portal/desktop/request/{bus.get_unique_name()[1:].replace('.', '_')}/{token}"
    bus.signal_subscribe("org.freedesktop.portal.Desktop", "org.freedesktop.portal.Request", "Response", path, None,
                         Gio.DBusSignalFlags.NONE, answered)
    options = {"handle_token": GLib.Variant("s", token), "interactive": GLib.Variant("b", False)}
    bus.call_sync("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", "org.freedesktop.portal.Screenshot",
                  "Screenshot", GLib.Variant("(sa{sv})", ("", options)), None, Gio.DBusCallFlags.NONE, 20_000, None)
    GLib.timeout_add_seconds(60, loop.quit)
    loop.run()
    if got.get("code") != 0:
        raise Problem("the desktop did not allow the screenshot")
    taken = Path(urllib.parse.unquote(urllib.parse.urlparse(got["values"]["uri"]).path))
    kept = Path(request["save"])
    kept.parent.mkdir(parents=True, exist_ok=True)
    shutil.move(taken, kept)
    return "Screenshot saved as " + str(kept)


def photo(request):
    gi.require_version("Gst", "1.0")
    from gi.repository import Gst
    Gst.init(None)
    # The first pictures of a camera are often dark: it is still finding the light.
    source = os.environ.get("AGENTIC_CAMERA", "autovideosrc")
    try:
        line = Gst.parse_launch(f"{source} ! videoconvert ! jpegenc quality=90 ! appsink name=out max-buffers=1 drop=false sync=false")
    except GLib.Error as e:
        raise Problem(f"the camera cannot be used: {e.message}")
    out, data = line.get_by_name("out"), None
    line.set_state(Gst.State.PLAYING)
    try:
        for _ in range(20):
            sample = out.emit("try-pull-sample", 8 * Gst.SECOND)
            if not sample:
                break
            data = sample.get_buffer().extract_dup(0, sample.get_buffer().get_size())
        if not data:
            error = line.get_bus().pop_filtered(Gst.MessageType.ERROR)
            raise Problem("the camera gave no picture" + (f": {error.parse_error()[0].message}" if error else ""))
    finally:
        line.set_state(Gst.State.NULL)
    Path(request["save"]).write_bytes(data)
    return "Photo saved as " + request["save"]


def location(_):
    try:
        gi.require_version("Geoclue", "2.0")
        from gi.repository import Geoclue
    except (ValueError, ImportError):
        raise Problem("this needs the package gir1.2-geoclue-2.0")
    stop = Gio.Cancellable()
    timer = threading.Timer(30, stop.cancel)
    timer.daemon = True
    timer.start()
    try:
        found = Geoclue.Simple.new_sync("com.agentic.Desktop", Geoclue.AccuracyLevel.EXACT, stop).get_location()
    except GLib.Error as e:
        raise Problem(f"the location is not known ({e.message}). Location services can be turned on in the system's settings, under Privacy")
    return f"Latitude {found.props.latitude:.5f}, longitude {found.props.longitude:.5f}, within about {found.props.accuracy:.0f} m."


ACTIONS = {"clipboard_get": clipboard, "clipboard_set": clipboard, "notify": notify, "open": open_it, "battery": battery,
           "volume": volume, "brightness": brightness, "media": media, "screenshot": screenshot,
           "photo": photo, "location": location}

if __name__ == "__main__":
    asked = json.load(sys.stdin)
    try:
        answer = {"text": ACTIONS[asked["action"]](asked)}
    except Problem as e:
        answer = {"error": str(e)}
    except GLib.Error as e:
        answer = {"error": e.message}
    except subprocess.TimeoutExpired:
        answer = {"error": "it did not answer in time"}
    json.dump(answer, sys.stdout)
