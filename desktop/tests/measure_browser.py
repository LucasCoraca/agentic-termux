"""What the browser's processes cost, with and without someone watching. Usage: measure_browser.py"""
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
STILL = "<h1>Still</h1><p>Nothing moves here."
MOVING = """<style>div{width:300px;height:200px;background:teal}</style><div id=d></div><script>var n=0;(function f(){n++;
d.style.transform='translateX('+n%600+'px)';requestAnimationFrame(f)})()</script>"""


def family(pid):
    out = subprocess.run(["pgrep", "-P", str(pid)], capture_output=True, text=True).stdout.split()
    return [str(pid), *(p for c in out for p in family(c))]


def cpu(pids):
    total = 0
    for p in pids:
        try:
            fields = Path("/proc", p, "stat").read_text().rsplit(")", 1)[1].split()
            total += int(fields[11]) + int(fields[12])
        except OSError:
            pass
    return total / os.sysconf("SC_CLK_TCK")


def memory(pids):
    total = 0
    for p in pids:
        try:
            total += sum(int(x.split()[1]) for x in Path("/proc", p, "smaps_rollup").read_text().splitlines() if x.startswith("Pss:"))
        except OSError:
            pass
    return total // 1024


def main():
    folder = tempfile.mkdtemp(prefix="browser-")
    host = subprocess.Popen([sys.executable, "-c", "import sys; from agentic.browser_host import main; main(*sys.argv[1:])",
                             folder + "/s", folder + "/data", folder], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, text=True, env={**os.environ, "AGENTIC_BROWSER_BUSY": "3", "PYTHONPATH": str(ROOT / "ui")})
    threading.Thread(target=lambda: [None for _ in host.stdout], daemon=True).start()

    def ask(**m):
        host.stdin.write(json.dumps({"id": 1, "b": "x", **m}) + "\n")
        host.stdin.flush()
    try:
        for name, page in (("still page", STILL), ("page that moves", MOVING)):
            path = Path(folder, "p.html")
            path.write_text(page)
            ask(m="load", url="about:blank")
            time.sleep(.5)
            ask(m="eval", script=f"document.open();document.write({json.dumps(page)});document.close();1")
            time.sleep(5.5)  # Past the moment in which the agent counts as busy.
            for watched in (False, True):
                frames = [0]
                if watched:
                    sock = socket.socket(socket.AF_UNIX)
                    sock.connect(folder + "/s")
                    sock.sendall(b'{"watch":"x","scale":1}\n')

                    def read():
                        data = b""
                        while True:
                            part, fds, _, _ = socket.recv_fds(sock, 65536, 8)
                            if not part:
                                return
                            for fd in fds:
                                os.close(fd)
                            *lines, data = (data + part).split(b"\n")
                            for line in lines:
                                m = json.loads(line)
                                if "frame" in m:
                                    frames[0] += 1
                                    sock.sendall(json.dumps({"drawn": m["frame"]}).encode() + b"\n")
                    threading.Thread(target=read, daemon=True).start()
                    time.sleep(.5)
                pids = family(host.pid)
                before, start, count = cpu(pids), time.monotonic(), frames[0]
                time.sleep(4)
                spent = time.monotonic() - start
                print(f"{name}, {'watched' if watched else 'not watched'}: {(cpu(pids) - before) / spent * 100:.1f} % of a core, "
                      f"{(frames[0] - count) / spent:.0f} pictures/s, {memory(pids)} MB")
                if watched:
                    sock.shutdown(socket.SHUT_RDWR)
                    time.sleep(.3)
    finally:
        host.stdin.close()
        host.wait(5)


if __name__ == "__main__":
    main()
