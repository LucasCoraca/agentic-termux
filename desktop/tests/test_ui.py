"""The real window against the real daemon, on a display that no one sees."""
import json
import os
import sys
import tempfile
import time
import traceback
import unittest
from pathlib import Path

import mock_llm
from harness import Daemon
from screens import Keyboard, Screen, offscreen, stop

SAMPLES = mock_llm.TABLE + """
# Title with `code` & <tags>

1. first
   more of it
2. second

   - nested *one*
   - nested two

> quoted **text**
> goes on

~~~
fence without a language
~~~

---

A [link][later] and an unfinished **bold

- [x] loose

- items

[later]: https://example.com
"""


def shape(widget):
    """What a widget shows, as nested lists."""
    from gi.repository import Gtk
    if isinstance(widget, Gtk.Label):
        return [widget.get_label(), sorted(widget.get_css_classes())]
    parts = []
    child = widget.get_first_child()
    while child:
        parts.append(shape(child))
        child = child.get_next_sibling()
    return [type(widget).__name__, parts]


class WindowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        os.environ["G_DEBUG"] = "fatal-criticals"  # A misused widget ends the test instead of printing a line.
        cls.d = Daemon()
        cls.server = offscreen()
        try:
            from harness import Client
            c = Client()
            cls.d.configure(c)
            c.client.close()
            cls.s = Screen()
        except BaseException:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls):
        cls.d.close()
        stop(cls.server)

    def setUp(self):
        # An error in a callback is only printed otherwise.
        self.errors = []
        sys.excepthook = lambda *e: self.errors.append("".join(traceback.format_exception(*e)))
        self.addCleanup(lambda: self.assertEqual(self.errors, []))
        self.w = self.s.window
        self.d.llm.RequestHandlerClass.delay = 0.0
        self.w.new()
        self.w._folder = str(self.d.work)
        self.w._mode = "free"

    def send(self, text, wait=True):
        before = len(self.w.chat.items)
        self.w.composer.set(text)
        self.w.composer._pressed()
        self.s.until(lambda: len(self.w.chat.items) > before)
        if wait:
            self.s.until(lambda: not self.w._running and len(self.w.chat.items) > before + 1)

    def shown(self):
        """The chat agrees with what the daemon saved."""
        answer = []
        self.w.call("conversation.open", lambda r, e: answer.append(r), conversation=self.w.current)
        self.s.until(lambda: answer)
        self.assertEqual(self.w.chat.items, answer[0]["items"])
        return self.w.chat._views

    def test_streamed_markdown_equals_whole(self):
        from agentic.markdown import Markdown
        whole = Markdown(str(self.d.work))
        whole.set_text(SAMPLES)
        for step in (1, 7, 40):
            grown = Markdown(str(self.d.work))
            for end in range(step, len(SAMPLES) + step, step):
                grown.set_text(SAMPLES[:end])
            grown.set_text(SAMPLES, whole=True)
            self.assertEqual(shape(grown), shape(whole), step)

    def test_a_whole_run(self):
        self.send("Look at this computer")
        views = self.shown()
        self.assertEqual([i["type"] for i in self.w.chat.items], ["user", "assistant", "tool", "tool", "tool", "assistant"])
        self.assertFalse(views[1]._thought.open)
        self.assertTrue(views[1]._thought_label.get_text().startswith("Thought"))
        views[2].toggle()
        self.assertIn("%", views[2]._output.get_text())
        self.s.wait(0.5)
        scroll = views[2]._scroll.get_vadjustment()
        self.assertLessEqual(scroll.get_upper(), scroll.get_page_size() + 1)  # Short output needs no scrolling.
        self.assertIn("file://", json.dumps(shape(views[5])))  # report.md exists, so it is a link.
        self.assertEqual(self.w._title.get_text(), "Look at this computer")

    def test_permission_from_the_composer(self):
        self.w._mode = "ask"
        self.send("RUN echo yes > made.txt", wait=False)
        self.s.until(lambda: self.w.composer._question)
        self.assertIn("made.txt", self.w.composer._ask_text.get_text())
        self.assertFalse((self.d.work / "made.txt").exists())
        self.w.composer._answer("allow")
        self.s.until(lambda: not self.w._running and self.w.chat.items[-1]["type"] == "assistant")
        self.assertTrue((self.d.work / "made.txt").exists())
        self.assertIsNone(self.w.composer._question)

    def test_leaving_and_coming_back_to_a_run(self):
        self.send("SLOW", wait=False)
        first = self.w.current
        self.s.until(lambda: self.w.chat.items[-1].get("content"))
        self.w.new()
        self.assertFalse(self.w._running)
        self.assertEqual(self.w.chat.items, [])
        for _ in range(5):  # Back and forth, faster than answers come.
            self.w.open(first)
            self.w.new()
        self.w.open(first)
        self.s.until(lambda: len(self.w.chat.items) == 2 and self.w._running)
        size = len(self.w.chat.items[1]["content"])
        self.s.until(lambda: len(self.w.chat.items[1]["content"]) > size + 30)
        self.w._stop()
        self.s.until(lambda: not self.w._running)
        text = self.w.chat.items[1]["content"].split()
        self.assertEqual(text, [f"word{i}" for i in range(len(text))])
        self.shown()

    def test_rewind_puts_the_message_back(self):
        self.send("first message")
        self.send("second message")
        self.w.call("conversation.rollback", lambda item, e: self.w.composer.set(item["content"]), conversation=self.w.current, index=2)
        self.s.until(lambda: self.w.composer.text == "second message")
        self.s.until(lambda: len(self.w.chat.items) == 2)
        self.assertEqual(len(self.shown()), 2)
        self.w.composer.set("")

    def test_long_conversation_shows_its_end_and_loads_the_rest(self):
        items = [{"type": "user" if i % 2 == 0 else "assistant", "content": f"message **{i}**"} for i in range(200)]
        self.w.chat.show(items, str(self.d.work), False)
        self.w._stack.set_visible_child_name("chat")
        self.s.wait(0.4)
        a = self.w.chat._adjustment
        self.assertEqual(len(self.w.chat._views), 40)
        self.assertAlmostEqual(a.get_value(), a.get_upper() - a.get_page_size(), delta=2)
        a.set_value(0)
        from_end = a.get_upper()
        self.w.chat._load_earlier()
        self.s.wait(0.3)
        self.assertEqual(len(self.w.chat._views), 80)
        self.assertAlmostEqual(a.get_upper() - a.get_value(), from_end, delta=2)  # The view did not jump.

    def test_scrolling_up_is_respected(self):
        items = [{"type": "user", "content": f"message {i}"} for i in range(60)]
        self.w.chat.show(items, str(self.d.work), False)
        self.w._stack.set_visible_child_name("chat")
        self.s.wait(0.4)
        a = self.w.chat._adjustment
        a.set_value(100)
        self.w.chat.add(60, {"type": "assistant", "content": "text\n\n" * 20})
        self.s.wait(0.3)
        self.assertAlmostEqual(a.get_value(), 100, delta=2)
        self.w.chat.follow()
        self.w.chat.append_text(60, "content", "more\n\n" * 20)
        self.s.wait(0.3)
        self.assertAlmostEqual(a.get_value(), a.get_upper() - a.get_page_size(), delta=2)

    def test_large_pictures_are_scaled_down(self):
        from gi.repository import GdkPixbuf
        path = os.path.join(tempfile.mkdtemp(dir=self.d.home), "big.png")
        GdkPixbuf.Pixbuf.new(GdkPixbuf.Colorspace.RGB, True, 8, 3000, 1500).savev(path, "png", [], [])
        self.w.composer.add_files([self.w.composer._import(path)])
        copy = self.w.composer.files[0]
        self.assertEqual(GdkPixbuf.Pixbuf.get_file_info(copy)[1:], (1568, 784))
        self.assertTrue(Path(path).exists())
        self.w.composer.set("")

    def test_errors_are_shown_and_menus_open(self):
        self.send("FAIL")
        self.assertEqual(self.w.chat.items[-1]["type"], "error")
        self.assertGreater(self.w._main_menu().get_n_items(), 2)
        self.w._picker.popup()
        self.s.wait(0.3)
        self.w._picker.popdown()
        self.w.show_settings()
        d = self.w._dialog
        for page in (lambda: d._open_provider(None), lambda: d._open_provider(d.settings["providers"][0]), d._open_prompt, d._open_memory):
            page()
            self.s.wait(0.3)
            self.assertTrue(d.pop_subpage())
            self.s.wait(0.3)
        from agentic import extensions
        for page in (extensions.McpPage, extensions.SkillsPage):
            page(d, lambda: None)
            self.s.wait(0.3)
            self.assertTrue(d.pop_subpage())
            self.s.wait(0.3)
        d.force_close()
        self.s.until(lambda: self.w._dialog is None)

    def test_try_again_after_an_error(self):
        self.send("FAIL")
        self.w.try_again()
        self.s.until(lambda: not self.w.chat.items)
        self.s.until(lambda: not self.w._running and len(self.w.chat.items) == 2)
        self.assertEqual([i["type"] for i in self.w.chat.items], ["user", "error"])

    def test_retry_counts_down(self):
        self.w._show_status("Can't reach the model server, retrying in 2s (1/5)")
        self.s.until(lambda: "retrying in 1s" in self.w._status.get_text(), 3)
        self.w._show_status("")

    def test_keyboard(self):
        from gi.repository import Gdk, GLib
        box = self.w.composer
        keys = Keyboard()
        keys.press("Shift_L")  # The compositor only has a keyboard from the first key on, which it keeps.
        self.s.until(self.w.is_active)
        box.view.grab_focus()
        self.s.wait(0.3)
        for key in "hi":
            keys.press(key)
        keys.press("Shift_L", "Return")
        keys.press("a")
        self.s.until(lambda: box.text == "hi\na")
        keys.press("Return")
        self.s.until(lambda: self.w.chat.items and self.w.chat.items[0]["content"] == "hi\na")
        self.assertEqual(box.text, "")
        self.s.until(lambda: not self.w._running and len(self.w.chat.items) == 2)
        # A picture on the clipboard becomes an attachment.
        picture = Gdk.MemoryTexture.new(4, 4, Gdk.MemoryFormat.R8G8B8, GLib.Bytes.new(bytes(48)), 12)
        self.w.get_clipboard().set_content(Gdk.ContentProvider.new_for_bytes("image/png", picture.save_to_png_bytes()))
        keys.press("Control_L", "v")
        self.s.until(lambda: box.files)
        self.assertTrue(Path(box.files[0]).exists())
        box.set("")
        self.w.get_clipboard().set_content(Gdk.ContentProvider.new_for_bytes(
            "text/uri-list", GLib.Bytes.new(f"file://{self.d.work}/some%20file.txt\r\n".encode())))
        (self.d.work / "some file.txt").write_text("x")
        keys.press("Control_L", "v")
        self.s.until(lambda: box.files == [f"{self.d.work}/some file.txt"])
        box.set("")
        self.w.get_clipboard().set_content(Gdk.ContentProvider.new_for_bytes("text/plain;charset=utf-8", GLib.Bytes.new(b"words")))
        keys.press("Control_L", "v")
        self.s.until(lambda: box.text == "words")
        box.set("")
        keys.press("Control_L", "n")
        self.s.until(lambda: self.w.current is None)
        self.send("SLOW", wait=False)
        self.s.until(lambda: self.w._running)
        keys.press("Escape")
        self.s.until(lambda: not self.w._running)

    def test_search(self):
        self.send("Um pão de açúcar")
        found = []
        self.w._search("pao", found.append)
        self.s.until(lambda: found)
        self.assertIn(self.w.current, [h["id"] for h in found[0]])


if __name__ == "__main__":
    unittest.main()
