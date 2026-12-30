"""How light it is: start time, memory, and processor use while idle and while a reply streams in."""
import os
import subprocess
import time

from harness import ROOT, Client, Daemon
from screens import offscreen, stop

TICKS = os.sysconf("SC_CLK_TCK")


def memory(pid):
    """Its own memory and its share of what it has in common with others, in MB."""
    for line in open(f"/proc/{pid}/smaps_rollup"):
        if line.startswith("Pss:"):
            return int(line.split()[1]) / 1024


def cpu(pid):
    fields = open(f"/proc/{pid}/stat").read().rsplit(")", 1)[1].split()
    return (int(fields[11]) + int(fields[12])) / TICKS


def load(pids, seconds):
    before = [cpu(p) for p in pids]
    time.sleep(seconds)
    return [100 * (cpu(p) - b) / seconds for p, b in zip(pids, before)]


def main():
    d = Daemon(delay=0.012)  # About 80 words a second.
    server = offscreen()
    ui = None
    try:
        def start():
            """Seconds until the window has the daemon's answer, seen from outside: it asks to watch."""
            log = d.home / "started"
            log.unlink(missing_ok=True)
            env = {**os.environ, "PYTHONPATH": str(ROOT / "ui"), "MEASURE": str(log)}
            code = ("import os,sys;from agentic import app,window;c=window.Window.connected\n"
                    "def f(s,h):\n c(s,h);s.add_tick_callback(lambda *_:open(os.environ['MEASURE'],'w').close() or False)\n"
                    "window.Window.connected=f;sys.exit(app.main())")
            begin = time.monotonic()
            process = subprocess.Popen(["dbus-run-session", "--", "python3", "-c", code], env=env, stderr=subprocess.DEVNULL)
            while not log.exists():
                if time.monotonic() - begin > 20:
                    raise TimeoutError
                time.sleep(0.002)
            return process, time.monotonic() - begin

        def children(pid):
            return [int(p) for p in subprocess.run(["pgrep", "-P", str(pid), "python3"], capture_output=True, text=True).stdout.split()]

        ui, cold = start()
        print(f"start, daemon not running  {cold:.2f} s")
        for pid in children(ui.pid):
            os.kill(pid, 15)
        ui.wait()
        ui, warm = start()
        print(f"start, daemon running      {warm:.2f} s")
        c = Client()
        d.configure(c)
        window = children(ui.pid)[0]
        daemon = int(subprocess.run(["pgrep", "-f", f"user.home={d.home} "], capture_output=True, text=True).stdout.split()[0])
        time.sleep(2)
        print(f"memory, idle               window {memory(window):.0f} MB, daemon {memory(daemon):.0f} MB")
        print("processor, idle            window %.1f %%, daemon %.1f %%" % tuple(load([window, daemon], 5)))
        conversation = c.new(d.work)
        # The open window shows it: started again with --conversation it would be a second one.
        for pid in children(ui.pid):
            os.kill(pid, 15)
        ui.wait()
        env = {**os.environ, "PYTHONPATH": str(ROOT / "ui")}
        ui = subprocess.Popen(["dbus-run-session", "--", str(ROOT / "bin/agentic-desktop"), "--conversation", conversation],
                              env=env, stderr=subprocess.DEVNULL)
        time.sleep(2)
        window = children(ui.pid)[0]
        c.ask("run.send", conversation=conversation, text="SLOW")
        time.sleep(1)
        print("processor, reply streaming window %.1f %%, daemon %.1f %%" % tuple(load([window, daemon], 6)))
        print(f"memory, after that         window {memory(window):.0f} MB, daemon {memory(daemon):.0f} MB")
    finally:
        if ui:
            for pid in children(ui.pid):
                os.kill(pid, 15)
            ui.wait()
        d.close()
        stop(server)


if __name__ == "__main__":
    main()
