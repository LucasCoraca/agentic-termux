"""Rings an alarm or a timer until it is stopped. Started by a systemd timer. Usage: ring.py UNIT ONCE TITLE [LABEL]"""
import os
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path

from gi.repository import GLib

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from notify import Shown  # noqa: E402

SOUNDS = ("/usr/share/sounds/freedesktop/stereo/alarm-clock-elapsed.oga", "/usr/share/sounds/freedesktop/stereo/complete.oga")
PLAYERS = (("pw-play",), ("paplay",), ("gst-play-1.0", "-q", "--no-interactive"), ("canberra-gtk-play", "-f"))
LONGEST = 5 * 60


def forget(unit):
    """An alarm that rings once leaves nothing behind."""
    folder = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "systemd" / "user"
    systemctl = [os.environ.get("AGENTIC_SYSTEMCTL", "systemctl"), "--user"]
    subprocess.run([*systemctl, "disable", unit + ".timer"], check=False, capture_output=True)
    for kind in ("timer", "service"):
        (folder / f"{unit}.{kind}").unlink(missing_ok=True)


def main():
    unit, once, title, *label = sys.argv[1:]
    text = label[0] if label else ""
    sound = next((s for s in SOUNDS if os.path.exists(s)), None)
    player = next((p for p in PLAYERS if shutil.which(p[0])), None)
    ended = threading.Event()

    def play():
        while sound and player and not ended.is_set():
            begin = time.monotonic()
            playing = subprocess.Popen([*player, sound], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            while playing.poll() is None and not ended.wait(0.1):
                pass
            if playing.poll() is None:
                playing.terminate()
            ended.wait(max(0.3, 1 - (time.monotonic() - begin)))

    ringing = threading.Thread(target=play)
    ringing.start()
    loop = GLib.MainLoop()
    answer = []

    def done(action):
        answer.append(action)
        loop.quit()
    try:
        shown = Shown()
        number = shown.show(title, text, ["stop", "Stop", "snooze", "Snooze 10 min"], done, "alarm-symbolic", urgent=True)
        GLib.timeout_add_seconds(LONGEST, loop.quit)
        loop.run()
        if not answer:
            shown.waiting.clear()
        elif answer[0] and number in shown.waiting:
            shown.close(number)
    except GLib.Error:
        ended.wait(60)  # Not shown, but heard.
    ended.set()
    ringing.join()
    if once == "yes":
        forget(unit)
    if "snooze" in answer:
        subprocess.run(["systemd-run", "--user", "--quiet", "--collect", "--on-active=10min", "--timer-property=AccuracySec=1s",
                        sys.executable, os.path.abspath(__file__), unit, "no", title, *label], check=False)


if __name__ == "__main__":
    main()
