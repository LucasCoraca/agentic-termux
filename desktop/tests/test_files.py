"""The file panel, links to files, miniatures and attachments, in the real window."""
import json
import os
import shutil
import time
import unittest
from pathlib import Path

from harness import Client, Daemon
from screens import Screen, offscreen, stop

FIXTURES = Path(__file__).parent / "office"


def pdf(pages):
    """A PDF with a line of text on each page."""
    objects = ["<< /Type /Catalog /Pages 2 0 R >>",
               f"<< /Type /Pages /Count {pages} /Kids [{' '.join(f'{4 + 2 * i} 0 R' for i in range(pages))}] >>",
               "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    for i in range(pages):
        text = f"BT /F1 36 Tf 72 700 Td (Page number {i + 1}) Tj ET"
        objects += [f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents {5 + 2 * i} 0 R "
                    "/Resources << /Font << /F1 3 0 R >> >> >>", f"<< /Length {len(text)} >>\nstream\n{text}\nendstream"]
    out, offsets = "%PDF-1.4\n", []
    for i, body in enumerate(objects):
        offsets.append(len(out))
        out += f"{i + 1} 0 obj\n{body}\nendobj\n"
    table = "".join(f"{o:010d} 00000 n \n" for o in offsets)
    return (f"{out}xref\n0 {len(objects) + 1}\n0000000000 65535 f \n{table}trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\n"
            f"startxref\n{len(out)}\n%%EOF\n").encode()


def fill(work):
    """A folder with one file of each kind."""
    from gi.repository import GdkPixbuf
    (work / "src" / "deep").mkdir(parents=True, exist_ok=True)
    (work / "empty").mkdir(exist_ok=True)
    (work / ".hidden").write_text("x")
    (work / "src" / "main.py").write_text("".join(f"def f{i}(x):\n\treturn x * {i}\n\n" for i in range(200)))
    (work / "README.md").write_text("# Read me\n\nSee [the code](src/main.py#L30), `src/main.py:42` and `nothing.py`.\n\n| a | b |\n|---|---|\n| 1 | 2 |\n")
    (work / "page.html").write_text("<h1>hi</h1>")
    (work / "data.bin").write_bytes(bytes(range(256)))
    (work / "old.doc").write_bytes(b"\xd0\xcf\x11\xe0")
    (work / "paper.pdf").write_bytes(pdf(12))
    image = GdkPixbuf.Pixbuf.new(GdkPixbuf.Colorspace.RGB, False, 8, 900, 500)
    image.fill(0x3A5BF6FF)
    image.savev(str(work / "photo.png"), "png", [], [])
    for file in FIXTURES.iterdir():
        shutil.copy(file, work)


def labels(widget):
    from gi.repository import Gtk
    out = [widget.get_label()] if isinstance(widget, Gtk.Label) else []
    child = widget.get_first_child()
    while child:
        out += labels(child)
        child = child.get_next_sibling()
    return out


def find(widget, kind):
    if isinstance(widget, kind):
        return widget
    child = widget.get_first_child()
    while child:
        if found := find(child, kind):
            return found
        child = child.get_next_sibling()


class LinksTest(unittest.TestCase):
    """The same cases as FileLinksTest.java."""

    def test_links(self):
        os.environ["HOME"], home = "/home/me", os.environ["HOME"]
        try:
            from agentic.file_links import is_inside, looks_like_path, mention, parse, uri
            for link, expected in {
                "src/main.py": ("/home/me/project/src/main.py", 0), "./src/main.py": ("/home/me/project/src/main.py", 0),
                "../other/a.txt": ("/home/me/other/a.txt", 0), "/etc/hosts": ("/etc/hosts", 0), "~/notes.md": ("/home/me/notes.md", 0),
                "~": ("/home/me", 0), "file:///tmp/a%20b.txt": ("/tmp/a b.txt", 0), "src/main.py:42": ("/home/me/project/src/main.py", 42),
                "src/main.py:42:7": ("/home/me/project/src/main.py", 42), "README.md#L12-L20": ("/home/me/project/README.md", 12),
                "app.py:3": ("/home/me/project/app.py", 3), "https://example.com/a.py": None, "mailto:a@b.c": None, "tel:123": None, "": None,
            }.items():
                self.assertEqual(parse(link, "/home/me/project"), expected, link)
            for path in ("src/main.py", "README.md", "main.py:42", "~/notes", "app/build/"):
                self.assertTrue(looks_like_path(path), path)
            for text in ("npm install", "print(x)", "--force", "x = 1", "true", "https://a.b/c"):
                self.assertFalse(looks_like_path(text), text)
            self.assertFalse(is_inside("/home/me/project-old/a", "/home/me/project"))
            self.assertEqual(mention("/home/me/project/a/b", "/home/me/project"), "a/b")
            self.assertEqual(mention("/etc/x", "/home/me/project"), "/etc/x")
            self.assertEqual(parse(uri(("/a b/ç%.py", 7)), "/"), ("/a b/ç%.py", 7))
        finally:
            os.environ["HOME"] = home


class FilesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        os.environ["G_DEBUG"] = "fatal-criticals"
        cls.d = Daemon()
        cls.server = offscreen()
        try:
            c = Client()
            cls.d.configure(c)
            c.client.close()
            cls.s = Screen()
            fill(cls.d.work)
        except BaseException:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls):
        cls.d.close()
        stop(cls.server)

    def setUp(self):
        self.w = self.s.window
        self.w.panel.close()
        self.w.new()
        self.w._folder = str(self.d.work)
        self.w._mode = "free"
        self.w.composer.set("")

    def open(self, name, line=0):
        self.w.open_file(str(self.d.work / name), line)
        files = self.w._files
        self.s.until(lambda: files._place.get_visible_child_name() == "preview")
        self.s.wait(0.2)
        return files._place.get_child_by_name("preview")

    def names(self):
        store = self.w._files._store
        return [store.get_item(i).name for i in range(store.get_n_items())]

    def test_browsing(self):
        self.w.show_files()
        files = self.w._files
        self.s.until(lambda: files._shown_keys)
        names = self.names()
        self.assertEqual(names[:2], ["empty", "src"])
        self.assertEqual(names[-1], ".hidden")
        self.assertEqual(self.w.panel.current, "files")
        files._chosen(files._store.get_item(1))
        self.s.until(lambda: self.names() == ["deep", "main.py"])
        files._chosen(files._store.get_item(1))
        self.s.until(lambda: files._place.get_visible_child_name() == "preview")
        files.back()
        self.s.until(lambda: self.names() == ["deep", "main.py"])
        files.back()
        self.s.until(lambda: "README.md" in self.names())
        files.show_folder(str(self.d.work / "empty"))
        self.s.until(lambda: "empty" in files._note.get_text())
        # What the agent makes shows up by itself.
        (self.d.work / "empty" / "new.txt").write_text("new")
        self.s.until(lambda: self.names() == ["new.txt"])
        # Also without notices from the system.
        if files._monitor:  # None when the tests beside this one use up the system's watches.
            files._monitor.cancel()
        (self.d.work / "empty" / "new.txt").unlink()
        self.s.until(lambda: self.names() == [])
        files.mention(str(self.d.work / "src" / "main.py"))
        self.assertEqual(self.w.composer.text, "`src/main.py` ")
        self.w.show_files()
        self.assertIsNone(self.w.panel.current)

    def test_code_at_a_line(self):
        from gi.repository import Gtk
        view = find(self.open("src/main.py", 300), Gtk.TextView)
        self.s.wait(0.5)
        seen = view.get_visible_rect()
        first = view.get_line_at_y(seen.y)[0].get_line()
        last = view.get_line_at_y(seen.y + seen.height)[0].get_line()
        self.assertTrue(first < 299 < last, (first, last))
        self.assertGreater(first, 200)
        # The agent changes the file: the reader stays there.
        with open(self.d.work / "src" / "main.py", "a") as file:
            file.write("# the end\n")
        def again():
            new = find(self.w._files._place, Gtk.TextView)
            return new and new is not view and new.get_line_at_y(new.get_visible_rect().y)[0].get_line()
        self.s.until(again)
        self.s.wait(0.4)
        self.assertAlmostEqual(again(), first, delta=2)
        self.assertEqual(self.w.panel._title.get_text(), "main.py")
        self.w._files.back()  # Opened from outside: back closes.
        self.assertIsNone(self.w.panel.current)
        self.open("src/main.py", 3)
        self.w.panel.close()
        self.w.show_files()  # The button shows the folder, not that file.
        self.s.until(lambda: "README.md" in self.names() and self.w._files._place.get_visible_child_name() == "list")

    def test_long_text_is_cut(self):
        (self.d.work / "long.log").write_text("line\n" * 20_000)
        self.assertIn("first 5000 lines", " ".join(labels(self.open("long.log"))))
        (self.d.work / "min.js").write_text("a" * 400_000)
        start = time.monotonic()
        self.open("min.js")
        self.assertLess(time.monotonic() - start, 1.5)

    def test_markdown_and_its_links(self):
        text = " ".join(labels(self.open("README.md")))
        self.assertIn(f"file://{self.d.work}/src/main.py#L30", text)
        self.assertIn(f"file://{self.d.work}/src/main.py#L42", text)
        self.assertNotIn("nothing.py#", text)
        self.assertEqual(text.count("nothing.py"), 1)
        self.assertTrue(self.w._files._code.get_visible())
        self.w._files._toggle_source()
        self.s.wait(0.4)
        from gi.repository import Gtk
        self.assertIsNotNone(find(self.w._files._place.get_child_by_name("preview"), Gtk.TextView))

    def test_office(self):
        from gi.repository import WebKit
        for name, text in (("report.docx", "Quarterly report"), ("sales.xlsx", "Second sheet"), ("launch.pptx", "Product launch")):
            web = find(self.open(name), WebKit.WebView)
            self.s.until(lambda: not web.is_loading())
            answer = []
            self.s.wait(0.3)
            web.evaluate_javascript("innerWidth + 'x' + innerHeight", -1, None, None, None,
                                    lambda w, r: answer.append(w.evaluate_javascript_finish(r).to_string()))
            self.s.until(lambda: answer)
            self.assertEqual(answer.pop(), f"{web.get_width()}x{web.get_height()}", name)
            web.evaluate_javascript("document.body.textContent + (typeof show == 'function' ? (show(1), document.querySelectorAll('.sheet')[1].hidden) : '')",
                                    -1, None, None, None, lambda w, r: answer.append(w.evaluate_javascript_finish(r).to_string()))
            self.s.until(lambda: answer)
            self.assertIn(text, answer[0])
            if name == "sales.xlsx":
                self.assertTrue(answer[0].endswith("false"))  # The page's script works.
            # …but nothing can be loaded.
            answer.clear()
            web.call_async_javascript_function(f"return await fetch('http://127.0.0.1:{self.d.llm.server_port}/v1/models').then(r => 'got ' + r.status, e => 'blocked')",
                                               -1, None, None, None, None, lambda w, r: answer.append(w.call_async_javascript_function_finish(r).to_string()))
            self.s.until(lambda: answer)
            self.assertEqual(answer, ["blocked"])

    def test_pdf(self):
        from agentic.files import PdfPage
        preview = self.open("paper.pdf")
        page = find(preview, PdfPage)
        self.s.until(lambda: page.texture)
        self.assertAlmostEqual(page.get_height() / page.get_width(), 792 / 612, delta=0.01)
        self.assertIn("12 pages", self.w.panel._subtitle.get_text())
        (self.d.work / "broken.pdf").write_bytes(b"%PDF-1.4 nonsense")
        self.assertIn("Can't read", " ".join(labels(self.open("broken.pdf"))))

    def test_other_files(self):
        self.assertIn("No preview", " ".join(labels(self.open("data.bin"))))
        self.assertIn("old Office format", " ".join(labels(self.open("old.doc"))))
        self.open("photo.png")
        self.assertIn("900×500", self.w.panel._subtitle.get_text())
        opened = []
        self.w.open_in_browser = opened.append
        self.open("page.html")
        self.assertTrue(self.w._files._web.get_visible())
        self.w._files._open_web()
        del self.w.open_in_browser
        self.assertEqual(opened, [str(self.d.work / "page.html")])

    def test_what_the_agent_read_is_shown(self):
        from agentic.attachments import Miniature
        for name in ("photo.png", "paper.pdf", "sales.xlsx"):
            before = len(self.w.chat.items)
            self.w.composer.set("READ " + name)
            self.w.composer._pressed()
            self.s.until(lambda: len(self.w.chat.items) >= before + 3 and not self.w._running)
            tool = next(i for i in range(before, len(self.w.chat.items)) if self.w.chat.items[i]["type"] == "tool")
            item = self.w.chat.items[tool]
            if name == "photo.png":  # The model saw it, so the picture it saw was kept.
                self.assertTrue(os.path.exists(item["images"][0]))
            tile = find(self.w.chat._view(tool), Miniature)
            self.assertIsNotNone(tile, name)
            self.w.chat.follow()
            self.s.until(lambda: tile.get_child())
        self.assertIn("XLSX", labels(tile))
        tile.emit("clicked")
        self.s.until(lambda: self.w.panel.current == "files")

    def test_pdf_pages_reach_the_model(self):
        from mock_llm import Handler
        (self.d.work / "scan.pdf").write_bytes(pdf(2).replace(b"Tj", b"  "))
        self.w.composer.set("READ scan.pdf")
        self.w.composer._pressed()
        self.s.until(lambda: len(self.w.chat.items) >= 3 and not self.w._running)
        sent = json.dumps(Handler.requests[-1]["messages"])
        self.assertEqual(sent.count("data:image/jpeg"), 2)

    def test_large_pictures_are_made_smaller_for_the_model(self):
        import base64
        import re
        from gi.repository import GdkPixbuf
        from mock_llm import Handler
        noise = GdkPixbuf.Pixbuf.new_from_data(os.urandom(2400 * 1200 * 3), GdkPixbuf.Colorspace.RGB, False, 8, 2400, 1200, 7200)
        noise.savev(str(self.d.work / "big.png"), "png", [], [])
        noise.scale_simple(300, 200, 0).savev(str(self.d.work / "odd.bmp"), "bmp", [], [])
        for name, size in (("big.png", (1568, 784)), ("odd.bmp", (300, 200))):
            before = len(self.w.chat.items)
            self.w.composer.set("READ " + name)
            self.w.composer._pressed()
            self.s.until(lambda: len(self.w.chat.items) >= before + 3 and not self.w._running)
            data = re.findall(r"data:image/jpeg;base64,([^\"]+)", json.dumps(Handler.requests[-1]["messages"]))
            self.assertTrue(data, name)
            loader = GdkPixbuf.PixbufLoader()
            loader.write(base64.b64decode(data[-1]))
            loader.close()
            self.assertEqual((loader.get_pixbuf().get_width(), loader.get_pixbuf().get_height()), size)

    def test_attachments(self):
        c = self.w.composer
        c.attach([str(self.d.work / "photo.png"), str(self.d.work / "report.docx")])
        self.s.until(lambda: len(c.files) == 2)
        self.s.wait(0.3)
        self.assertTrue(c._vision.get_visible())
        self.assertIn("KB", " ".join(labels(c._strip)))
        self.w.composer.set("look", c.files)
        c._pressed()
        self.s.until(lambda: len(self.w.chat.items) >= 2 and not self.w._running)
        self.assertFalse(c._vision.get_visible())
        from agentic.attachments import Miniature
        tile = find(self.w.chat._views[0], Miniature)
        self.s.until(lambda: tile.get_child())
        self.assertGreater(tile.get_width(), tile.get_height() * 1.5)

    def test_choosing_a_folder(self):
        from agentic.folders import FolderDialog
        chosen = []
        dialog = FolderDialog(str(self.d.home / "Agent"), [str(self.d.work)], chosen.append)
        dialog.present(self.w)
        self.s.until(lambda: dialog._names.get_n_items() > 1)
        self.assertEqual(dialog._path.get_text(), "~/Agent")
        dialog.go(str(self.d.work))
        names = lambda: [dialog._names.get_string(i) for i in range(dialog._names.get_n_items())]
        self.s.until(lambda: "src" in names())
        dialog._path.set_text("~/nothing/here")
        dialog._typed(dialog._choose)
        self.assertEqual(chosen, [])
        dialog._path.set_text("~/work/src")
        dialog._typed(dialog._choose)
        self.assertEqual(chosen, [str(self.d.work / "src")])

    def test_camera(self):
        from agentic.camera import Camera
        photos = []
        dialog = Camera(photos.append, "videotestsrc is-live=true")
        dialog.present(self.w)
        self.s.until(lambda: dialog._shutter.get_sensitive())
        self.s.wait(0.5)
        dialog._take()
        self.assertEqual(photos[0][:2], b"\xff\xd8")
        self.s.until(lambda: dialog._pipeline is None)
        broken = Camera(photos.append, "v4l2src device=/dev/nothing")
        broken.present(self.w)
        self.s.until(lambda: any("can't be used" in t for t in labels(broken._place)))
        broken.force_close()


if __name__ == "__main__":
    unittest.main()
