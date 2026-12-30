"""A window that finds the background process of an earlier build."""
import subprocess
import time
import unittest

from harness import ROOT, Client, Daemon
from screens import Screen, offscreen, stop


class UpdateTest(unittest.TestCase):
    def test_replaced(self):
        d = Daemon()
        server = None
        try:
            old = subprocess.Popen([str(ROOT / "bin/agentic-daemon"), "-Dagentic.build="], stdin=subprocess.DEVNULL,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
            time.sleep(1.5)
            c = Client()
            self.assertEqual(c.ask("hello")["build"], "")
            d.configure(c)
            busy = c.new(d.work, "free")
            c.ask("run.send", conversation=busy, text="RUN sleep 10")
            c.wait("item.set", busy)
            server = offscreen()
            from agentic.app import App
            started = App._hello
            seen = []
            App._hello = lambda self, hello, error: (seen.append(hello["build"]), started(self, hello, error))
            s = Screen()  # Ready only once it is connected to the new one.
            self.assertIsNotNone(old.poll())
            self.assertGreater(len(seen), 2, "it waited for the work to finish")
            self.assertTrue(seen[-1])
            again = Client()
            items = again.ask("conversation.open", conversation=busy)["items"]
            self.assertEqual([i.get("status") for i in items if i["type"] == "tool"], ["done"])
            self.assertTrue(s.window.browser.button.get_visible())
        finally:
            d.close()
            if server:
                stop(server)


if __name__ == "__main__":
    unittest.main()
