"""File references the agent writes: links (`[x](src/a.py)`) and inline code (`src/a.py:42`).

Relative to the working folder, absolute, or under "~". A line comes as ":42", ":42:7" or "#L42".
The same rules as FileLinks.java in the Android app.
"""
import os
import re
from urllib.parse import quote, unquote

_SCHEME = re.compile(r"([a-zA-Z][a-zA-Z0-9+.-]*):(.*)", re.S)
_LINE = re.compile(r"(.+?)(?:#L(\d+)(?:-L?\d+)?|:(\d+)(?::\d+)?(?:-\d+)?)", re.S)
# Things in inline code that are not paths: spaces, quotes, operators, calls.
_NOT_PATH = re.compile(r"[\s\"'`<>|;,(){}\[\]=*$?!&^%@]")
_EXTENSION = re.compile(r".*[^./][.][A-Za-z0-9_-]{1,12}(?::\d+(?::\d+)?)?")


def parse(link, folder):
    """(path, line) of the file a link points to, line 0 for none; None for web and other links."""
    s = (link or "").strip()
    if not s or len(s) > 1024 or not folder:
        return None
    if s.startswith("file://"):
        s = s[len("file://"):]
    else:
        m = _SCHEME.fullmatch(s)
        # "app.py:12" is a file and a line, not a scheme.
        if m and not ("." in m[1] and m[2][:1].isdigit()):
            return None
    s = unquote(s)
    line = 0
    m = _LINE.fullmatch(s)
    if m:
        s, line = m[1], int(m[2] or m[3])
    if s == "~" or s.startswith("~/"):
        s = os.path.expanduser(s)
    return os.path.normpath(os.path.join(folder, s)), line


def looks_like_path(s):
    """Whether inline code could be a path; whether it exists is checked afterwards."""
    if not 2 <= len(s) <= 300 or s.startswith(("-", "http")) or _NOT_PATH.search(s):
        return False
    return "/" in s or s.startswith("~") or bool(_EXTENSION.fullmatch(s))


def resolve(link, folders):
    """Like parse, against the first of several folders where the file exists, else the last."""
    folders = [folders] if isinstance(folders, str) else list(folders or ())
    target = None
    for folder in folders:
        target = parse(link, folder)
        if target is None or os.path.exists(target[0]):
            return target
    return target


def uri(target):
    path, line = target
    return "file://" + quote(path) + (f"#L{line}" if line else "")


def is_inside(path, folder):
    return path == folder or path.startswith(folder.rstrip("/") + "/")


def mention(path, folder):
    """How the agent should see the path: relative to its folder when inside it."""
    return os.path.relpath(path, folder) if folder and is_inside(path, folder) else path


def display(path):
    home = os.path.expanduser("~")
    return "~" + path[len(home):] if is_inside(path, home) else path


def size(n):
    return f"{n} B" if n < 1024 else f"{round(n / 1024)} KB" if n < 1024 ** 2 else \
        f"{n / 1024 ** 2:.1f} MB" if n < 1024 ** 3 else f"{n / 1024 ** 3:.1f} GB"


def extension(path):
    name = os.path.basename(path)
    return name.rsplit(".", 1)[1].lower() if "." in name[1:] else ""
