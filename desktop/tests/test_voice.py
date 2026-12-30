"""Dictation and reading aloud, without models, network, microphone or speakers."""
import hashlib
import http.server
import io
import os
import sys
import tarfile
import tempfile
import threading
import time
import traceback
import unittest
import zipfile
from pathlib import Path

from harness import Client, Daemon
from screens import Screen, offscreen, stop

from agentic import voice_store, voice_text, voice_worker

# Stands in for the speech process: "says" at once unless told to wait, and hears one sentence.
FAKE = '''
import json, sys
def tell(**e): print(json.dumps(e), flush=True)
log = open(sys.argv[0] + ".log", "a")
for line in sys.stdin:
    job = json.loads(line)
    print(json.dumps(job), file=log, flush=True)
    if job["do"] == "listen":
        session = job["session"]
        tell(event="level", value=.8)
        tell(event="text", session=session, text="Hello there.")
    elif job["do"] == "enough":
        tell(event="text", session=session, text="And goodbye.")
        tell(event="heard", session=session)
'''


class TextTest(unittest.TestCase):
    def test_chunks(self):
        text = ("The sky bruised purple and grey, a slow spreading infection of storm clouds that swallowed the sun. "
                "The air grew heavy. Birds fell silent. Then the first drops fell.")
        self.assertEqual(voice_text.chunks(text, True), [
            "The sky bruised purple and grey,", "a slow spreading infection of storm clouds that swallowed the sun.",
            "The air grew heavy. Birds fell silent.", "Then the first drops fell."])
        first = text[:text.index(" The air")]
        self.assertEqual(voice_text.chunks(first, False), [first])
        self.assertEqual(voice_text.chunks("Ok. Use e.g. pkg install python. Version 3.12 is fine! Done?", True),
                         ["Ok. Use e.g. pkg install python.", "Version 3.12 is fine! Done?"])
        self.assertEqual(voice_text.chunks("Yes. No. Maybe so.", True), ["Yes. No. Maybe so."])

    def test_clean(self):
        self.assertEqual(voice_text.clean("## Done ✅\n\nSee [the *docs*](https://x.y/z) or `ls -la`:\n```sh\nrm x\n```\n- one\n- two"),
                         "Done. See the docs or ls -la: one two")
        self.assertEqual(voice_text.clean("At https://example.com/a?b=c now"), "At link now")

    def test_feeder_gives_whole_sentences_without_code(self):
        said = []
        feeder = voice_text.Feeder(lambda text, language: said.append((text, language)))
        for c in ("I created the file and ran the tests. They pass now.\n```\nsecret()\n```\n"
                  "Eu criei o arquivo e todos os testes estão passando agora. Fim"):
            feeder.feed(c)
        self.assertEqual(said[0], ("I created the file and ran the tests.", "en"))
        feeder.finish()
        self.assertNotIn("secret", str(said))
        self.assertEqual([said[-2][1], said[-1][0]], ["pt", "Fim"])

    def test_languages(self):
        for language, text in (
                ("en", "I created the file and ran the tests, all of them pass now."),
                ("pt", "Eu criei o arquivo e rodei os testes, todos estão passando agora."),
                ("pt", "Não consegui encontrar o arquivo. Você quer que eu crie um novo?"),
                ("es", "He creado el archivo y los tests pasan. ¿Quieres que haga algo más?"),
                ("fr", "J'ai créé le fichier et les tests passent. Voulez-vous que je fasse autre chose ?"),
                ("it", "Ho creato il file e i test sono tutti verdi. Vuoi che faccia anche questo?"),
                ("zh", "我已经创建了这个文件，所有测试都通过了。"), ("ja", "ファイルを作成しました。すべてのテストが通りました。"),
                ("hi", "मैंने फ़ाइल बना दी है और सभी परीक्षण पास हो गए हैं।"), (None, "OK"), (None, "ls -la"), (None, "")):
            self.assertEqual(voice_text.detect(text), language, text)
        tracker = voice_text.Tracker("en")
        self.assertEqual(tracker.next("Pronto, já atualizei o arquivo de configuração para você."), "pt")
        self.assertEqual(tracker.next("Feito."), "pt")
        self.assertEqual(voice_text.Tracker("en").next("Done."), "en")

    def test_voices(self):
        self.assertEqual(len(voice_text.VOICES), 54)
        for language, (_, voice, _) in voice_text.LANGUAGES.items():
            self.assertEqual(voice_text.VOICES[voice_text.voice_number(voice)][2], language)

    def test_noises_are_not_text(self):
        self.assertEqual([voice_worker.clean(t) for t in (" [Music] ", "(sighs)", "♪ la ♪", "...", " Hi  there. ")],
                         ["", "", "", "", "Hi there."])


class StoreTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name, "voice")
        self.files, self.asked = {}, []
        test = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                data = test.files[self.path]
                start = int((self.headers["Range"] or "bytes=0-")[6:-1])
                test.asked.append((self.path, start))
                self.send_response(206 if start else 200)
                self.end_headers()
                self.wfile.write(data[start:])

            def log_message(self, *_):
                pass
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.address = f"http://127.0.0.1:{server.server_port}"

        jar = io.BytesIO()
        with zipfile.ZipFile(jar, "w") as z:
            z.writestr("piper-phonemize/espeak-ng-data/phontab", "p")
            z.writestr("com/other.class", "x")
        runtime = (self.part("/lib", self.tar({f"v/lib/{n}": b"so" for n in voice_store._LIBRARIES})),)
        for name, value in (("_RUNTIMES", {os.uname().machine: runtime}), ("_PHONEMES", self.part("/jar", jar.getvalue())),
                            ("_VAD", self.part("/vad", b"vad"))):
            old = getattr(voice_store, name)
            setattr(voice_store, name, value)
            self.addCleanup(setattr, voice_store, name, old)
        self.model = voice_store.Whisper("base", "", "", "r", ("", 0), ("", 0))
        self.model.files = {n: self.part("/" + n, n.encode() * 1000) for n in ("tokens", "encoder", "decoder")}
        self.store = voice_store.Store(self.root)

    def part(self, path, data):
        self.files[path] = data
        return getattr(self, "address", "") + path, hashlib.sha256(data).hexdigest(), len(data)

    @staticmethod
    def tar(files):
        out = io.BytesIO()
        with tarfile.open(fileobj=out, mode="w:bz2") as t:
            for name, data in files.items():
                entry = tarfile.TarInfo(name)
                entry.size = len(data)
                t.addfile(entry, io.BytesIO(data))
        return out.getvalue()

    def fetch(self, model):
        self.store.download(model)
        end = time.monotonic() + 10
        while self.store.downloading and time.monotonic() < end:
            time.sleep(.005)
        return self.store.error

    def test_download_and_delete(self):
        whole = self.store.missing_bytes(self.model)
        self.assertEqual(whole, sum(map(len, self.files.values())))
        self.assertIsNone(self.fetch(self.model))
        self.assertTrue(self.store.installed(self.model))
        self.assertEqual((self.store.done, self.store.total, self.store.missing_bytes(self.model)), (whole, whole, 0))
        self.assertTrue((self.store.runtime / "espeak-ng-data" / "phontab").exists())
        self.assertFalse((self.store.runtime / "com").exists())
        self.assertEqual([p.name for p in self.root.glob("*.part")], [])

    def test_goes_on_where_it_stopped(self):
        url, sha, _ = self.model.files["encoder"]
        self.root.mkdir()
        self.store._partial(sha).write_bytes(self.files["/encoder"][:1234])
        self.assertIsNone(self.fetch(self.model))
        self.assertIn(("/encoder", 1234), self.asked)
        self.assertEqual((self.store.folder(self.model) / "encoder").read_bytes(), self.files["/encoder"])

    def test_a_changed_file_is_refused(self):
        self.files["/lib"] = b"x" * len(self.files["/lib"])
        self.assertIn("not the expected file", self.fetch(self.model))
        self.assertFalse(self.store.runtime.exists())
        self.assertEqual(list(self.root.glob("*.part")), [])

    def test_voice_archive(self):
        files = {f"k/{n}": b"1" for n in ("model.onnx", "voices.bin", "tokens.txt", "lexicon-zh.txt", "dict/a", "espeak-ng-data/b")}
        voice = voice_store.Voice("k", "", "", "model.onnx", *self.part("/voice", self.tar(files))[1:])
        voice.archive = self.part("/voice", self.files["/voice"])
        self.assertIsNone(self.fetch(voice))
        self.assertEqual(sorted(p.name for p in self.store.folder(voice).iterdir()),
                         [".ready", "lexicon-zh.txt", "model.onnx", "tokens.txt", "voices.bin"])
        voice.archive = self.part("/bad", self.tar({**files, "k/../../../evil": b"1"}))
        self.store.delete(voice)
        self.assertIn("Download failed", self.fetch(voice))
        self.assertFalse(self.store.folder(voice).exists())
        self.assertFalse((self.root.parent / "evil").exists())


class VoiceWindowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        os.environ["G_DEBUG"] = "fatal-criticals"
        cls.d = Daemon()
        cls.server = offscreen()
        try:
            from agentic import voice
            cls.voice = voice
            worker = cls.d.home / "fake.py"
            worker.write_text(FAKE)
            voice.WORKER = worker
            cls.log = Path(str(worker) + ".log")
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
        self.errors = []
        sys.excepthook = lambda *e: self.errors.append("".join(traceback.format_exception(*e)))
        self.addCleanup(lambda: self.assertEqual(self.errors, []))
        self.w = self.s.window
        self.v = self.w.voice
        self.w.new()
        self.w._folder, self.w._mode = str(self.d.work), "free"
        self.w.composer.set("")
        self.log.write_text("")

    def install(self):
        for folder in (self.v.store.runtime, *(self.v.store.folder(m) for m in (self.v.voice_model, self.v.dictation_model))):
            folder.mkdir(parents=True, exist_ok=True)
            (folder / ".ready").touch()

    def jobs(self, kind):
        import json
        return [j for j in map(json.loads, self.log.read_text().splitlines()) if j["do"] == kind]

    def test_1_asks_before_downloading(self):
        self.v.dictate()
        self.s.wait(.3)
        dialog = self.w.get_visible_dialog()
        self.assertIn("Download Whisper base (181 MB)", dialog.get_body())
        dialog.force_close()
        self.assertIsNone(self.v.store.downloading)
        self.assertEqual(self.v.dictation, "off")
        self.assertIsNone(self.v._worker)

    def test_dictation_goes_into_the_message(self):
        self.install()
        self.w.composer.set("First:")
        self.v.dictate()
        self.assertEqual(self.v.dictation, "listening")
        self.s.until(lambda: "Hello" in self.w.composer.text)
        self.v.dictate()
        self.s.until(lambda: self.v.dictation == "off")
        self.assertEqual(self.w.composer.text.strip(), "First: Hello there. And goodbye.")
        self.v.dictate()
        self.v.dictate()
        self.v.dictate()  # Changed their mind: nothing more arrives.
        self.w.composer.set("")
        self.s.wait(.2)
        self.assertEqual((self.v.dictation, self.w.composer.text), ("off", ""))

    def test_replies_are_read_while_they_stream(self):
        self.install()
        self.v.set_read_aloud(True)
        self.addCleanup(self.v.set_read_aloud, False)
        self.w.composer.set("Hello")
        self.w.composer._pressed()
        self.s.until(lambda: not self.w._running and len(self.w.chat.items) > 1 and self.jobs("say"))
        self.assertTrue(self.jobs("prepare"))
        self.assertTrue(self.v.speaking)
        self.assertEqual(self.v._button.get_icon_name(), "oc-stop-symbolic")
        self.v._button.emit("clicked")
        self.assertFalse(self.v.speaking)
        self.s.until(lambda: self.jobs("quiet"))
        # The same button reads it again; dictating silences it.
        before = len(self.jobs("say"))
        button = self.w.chat._views[-1]._actions.get_first_child()
        self.assertEqual(button.get_icon_name(), "oc-speak-symbolic")
        button.emit("clicked")
        self.s.until(lambda: len(self.jobs("say")) > before)
        self.v.dictate()
        self.assertFalse(self.v.speaking)
        self.assertEqual(button.get_icon_name(), "oc-speak-symbolic")
        self.v._forget()

    def test_settings_are_kept(self):
        self.install()
        self.w.show_settings()
        self.v.set(speed=1.25, voices={"en": "bf_emma"})
        again = self.voice.json.loads(self.v._file.read_text())
        self.assertEqual((again["speed"], again["voices"]), (1.25, {"en": "bf_emma"}))
        self.w._dialog.force_close()
        self.s.wait(.3)
        self.assertEqual(self.v.listeners, [])
        self.v.set(speed=1.0, voices={})

    def test_the_process_ends_when_idle(self):
        self.install()
        self.v.preview("en")
        worker = self.v._worker
        self.v.quiet()
        self.assertTrue(self.v._idle_source)
        self.v._end_worker()
        worker.wait(5)
        self.assertEqual(worker.returncode, 0)


if __name__ == "__main__":
    unittest.main()
