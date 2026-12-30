"""Speaks and listens, in a process of its own that lives only while there is something to say or hear.

The window writes one JSON object per line to its input and reads what happened from its output:

    {"do": "prepare", "tts": {...}}                          loads the voice
    {"do": "say", "gen", "text", "language", "voice", "sid", "speed", "tts": {...}}
    {"do": "quiet", "gen"}                                   stops at once; older generations are dropped
    {"do": "listen", "session", "stt": {...}}                opens the microphone
    {"do": "enough"}                                         closes it; what was said is still written down
    {"do": "forget"}                                         closes it and drops the rest

It ends when its input does. AGENTIC_VOICE_PLAY and AGENTIC_VOICE_RECORD replace the programs for sound (tests).
"""
import array
import ctypes
import json
import math
import os
import queue
import re
import select
import shlex
import shutil
import subprocess
import sys
import threading
import time
from ctypes import POINTER, c_char_p, c_float, c_int32, c_int64, c_void_p

RATE = 16000  # What Whisper hears.
BLOCK = 512  # Samples the speech detector takes at a time.
AHEAD_SECONDS = 60  # Speech made in advance, at most.
LEAD = RATE * 4 // 10  # Kept from before a phrase: the detector notices speech a little late and would cut its first word.

# ---------------------------------------------------------------- sherpa-onnx, C interface of 2.0.3


def _struct(name, fields):
    """A C struct from "type name" pairs: s string, i int32, f float, or another struct."""
    kinds = {"s": c_char_p, "i": c_int32, "f": c_float}
    return type(name, (ctypes.Structure,), {"_fields_": [(n, kinds.get(k, k)) for k, n in fields]})


def _fields(text):
    return [tuple(part.split(":")) for part in text.split()]


Whisper = _struct("Whisper", _fields("s:encoder s:decoder s:language s:task i:tail i:token_times i:segment_times"))
_Three = _struct("Three", _fields("s:a s:b s:c"))
_One = _struct("One", _fields("s:a"))
_Two = _struct("Two", _fields("s:a s:b"))
RecognizerModel = _struct("RecognizerModel", [
    (_Three, "transducer"), (_One, "paraformer"), (_One, "nemo"), (Whisper, "whisper"), (_One, "tdnn"),
    *_fields("s:tokens i:threads i:debug s:provider s:type s:unit s:bpe s:telespeech"),
    (_struct("SenseVoice", _fields("s:a s:b i:c")), "sense_voice"),
    (_struct("Moonshine", _fields("s:a s:b s:c s:d s:e")), "moonshine"), (_Two, "fire_red"), (_One, "dolphin"),
    (_One, "zipformer"), (_struct("Canary", _fields("s:a s:b s:c s:d i:e")), "canary"), (_One, "wenet"),
    (_One, "omnilingual"), (_One, "medasr"),
    (_struct("FunAsr", _fields("s:a s:b s:c s:d s:e s:f i:g f:h f:i i:j s:k i:l s:m")), "funasr"),
    (_One, "fire_red_ctc"), (_struct("Qwen", _fields("s:a s:b s:c s:d i:e i:f f:g f:h i:i s:j")), "qwen"),
    (_struct("Cohere", _fields("s:a s:b s:c i:d i:e")), "cohere")])
Recognizer = _struct("Recognizer", [
    (_struct("Features", _fields("i:rate i:dim")), "features"), (RecognizerModel, "model"),
    (_struct("Lm", _fields("s:a f:b")), "lm"),
    *_fields("s:decoding i:paths s:hotwords f:hotwords_score s:fsts s:fars f:penalty"), (_Three, "homophones"),
    (_struct("Graph", _fields("s:a i:b")), "graph")])
Silero = _struct("Silero", _fields("s:model f:threshold f:min_silence f:min_speech i:window f:max_speech"))
Detector = _struct("Detector", [(Silero, "silero"), *_fields("i:rate i:threads s:provider i:debug"), (Silero, "ten")])
Kokoro = _struct("Kokoro", _fields("s:model s:voices s:tokens s:data f:length_scale s:dict s:lexicon s:lang"))
VoiceModel = _struct("VoiceModel", [
    (_struct("Vits", _fields("s:a s:b s:c s:d f:e f:f f:g s:h")), "vits"), *_fields("i:threads i:debug s:provider"),
    (_struct("Matcha", _fields("s:a s:b s:c s:d s:e f:f f:g s:h")), "matcha"), (Kokoro, "kokoro"),
    (_struct("Kitten", _fields("s:a s:b s:c s:d f:e s:f")), "kitten"),
    (_struct("Zipvoice", _fields("s:a s:b s:c s:d s:e s:f f:g f:h f:i f:j")), "zipvoice"),
    (_struct("Pocket", _fields("s:a s:b s:c s:d s:e s:f s:g i:h")), "pocket"),
    (_struct("Supertonic", _fields("s:a s:b s:c s:d s:e s:f s:g")), "supertonic")])
Speaker = _struct("Speaker", [(VoiceModel, "model"), *_fields("s:fsts i:sentences s:fars f:silence_scale")])


class Generation(ctypes.Structure):
    _fields_ = [("silence_scale", c_float), ("speed", c_float), ("sid", c_int32), ("reference", c_void_p),
                ("reference_len", c_int32), ("reference_rate", c_int32), ("reference_text", c_char_p), ("steps", c_int32),
                ("extra", c_char_p), ("phonemes", POINTER(c_int32)), ("lengths", POINTER(c_int32)), ("count", c_int32),
                ("tokens", c_void_p), ("tokens_lens", c_void_p), ("tokens_count", c_int32)]


class Segment(ctypes.Structure):
    _fields_ = [("start", c_int64), ("samples", POINTER(c_float)), ("n", c_int32)]


class Text(ctypes.Structure):
    _fields_ = [("text", c_char_p)]  # The first of its fields; the rest is not used.


OnAudio = ctypes.CFUNCTYPE(c_int32, POINTER(c_float), c_int32, c_float, c_void_p)

_sherpa = _piper = None
_loading = threading.Lock()


def sherpa(runtime):
    global _sherpa
    with _loading:
        if _sherpa is None:
            ctypes.CDLL(f"{runtime}/libonnxruntime.so", ctypes.RTLD_GLOBAL)
            lib = ctypes.CDLL(f"{runtime}/libsherpa-onnx-c-api.so")
            p, i, f = c_void_p, c_int32, POINTER(c_float)
            for name, result, args in (
                    ("CreateOfflineTts", p, [POINTER(Speaker)]), ("DestroyOfflineTts", None, [p]),
                    ("OfflineTtsSampleRate", i, [p]),
                    ("OfflineTtsGenerateWithConfig", p, [p, c_char_p, POINTER(Generation), OnAudio, p]),
                    ("DestroyOfflineTtsGeneratedAudio", None, [p]),
                    ("CreateOfflineRecognizer", p, [POINTER(Recognizer)]), ("DestroyOfflineRecognizer", None, [p]),
                    ("CreateOfflineStream", p, [p]), ("DestroyOfflineStream", None, [p]),
                    ("AcceptWaveformOffline", None, [p, i, f, i]), ("DecodeOfflineStream", None, [p, p]),
                    ("GetOfflineStreamResult", POINTER(Text), [p]), ("DestroyOfflineRecognizerResult", None, [POINTER(Text)]),
                    ("CreateVoiceActivityDetector", p, [POINTER(Detector), c_float]),
                    ("DestroyVoiceActivityDetector", None, [p]),
                    ("VoiceActivityDetectorAcceptWaveform", None, [p, f, i]), ("VoiceActivityDetectorEmpty", i, [p]),
                    ("VoiceActivityDetectorFront", POINTER(Segment), [p]), ("VoiceActivityDetectorPop", None, [p]),
                    ("VoiceActivityDetectorFlush", None, [p]), ("DestroySpeechSegment", None, [POINTER(Segment)])):
                function = getattr(lib, "SherpaOnnx" + name)
                function.restype, function.argtypes = result, args
            _sherpa = lib
        return _sherpa


def phonemes(runtime, text, voice):
    """How espeak-ng says a text: a list of code points for each sentence."""
    global _piper
    if _piper is None:
        lib = ctypes.CDLL(f"{runtime}/libpiper_phonemize_core.so")
        for name, result, args in (
                ("Initialize", c_int32, [c_char_p]), ("Text", c_void_p, [c_char_p, c_char_p]),
                ("ResultGetNumSentences", c_int32, [c_void_p]), ("ResultGetNumPhonemes", c_int32, [c_void_p, c_int32]),
                ("ResultGetPhonemes", POINTER(c_int32), [c_void_p, c_int32]), ("DestroyResult", None, [c_void_p])):
            function = getattr(lib, "PiperPhonemize" + name)
            function.restype, function.argtypes = result, args
        lib.PiperPhonemizeInitialize(f"{runtime}/espeak-ng-data".encode())
        _piper = lib
    result = _piper.PiperPhonemizeText(text.encode(), voice.encode())
    if not result:
        raise OSError(f"cannot pronounce this (as {voice})")
    try:
        return [_piper.PiperPhonemizeResultGetPhonemes(result, s)[:_piper.PiperPhonemizeResultGetNumPhonemes(result, s)]
                for s in range(_piper.PiperPhonemizeResultGetNumSentences(result))]
    finally:
        _piper.PiperPhonemizeDestroyResult(result)


# ---------------------------------------------------------------- talking to the window

_out = threading.Lock()


def tell(event, **values):
    with _out:
        try:
            sys.stdout.write(json.dumps({"event": event, **values}) + "\n")
            sys.stdout.flush()
        except (BrokenPipeError, ValueError):
            os._exit(0)  # The window is gone.


def sound_program(kind, rate):
    """The program that plays from its input, or records to its output, 32-bit floats of one channel."""
    given = os.environ.get("AGENTIC_VOICE_PLAY" if kind == "play" else "AGENTIC_VOICE_RECORD")
    if given:
        return shlex.split(given)
    if shutil.which(f"pw-{kind}"):
        return [f"pw-{kind}", "--raw", "--format", "f32", "--rate", str(rate), "--channels", "1",
                *(["--media-role", "Accessibility"] if kind == "play" else []), "-"]
    if shutil.which("gst-launch-1.0"):
        if kind == "play":
            return ["gst-launch-1.0", "-q", "fdsrc", "fd=0", "!", "rawaudioparse", "format=pcm", "pcm-format=f32le",
                    f"sample-rate={rate}", "num-channels=1", "!", "audioconvert", "!", "audioresample", "!", "autoaudiosink"]
        return ["gst-launch-1.0", "-q", "autoaudiosrc", "!", "audioconvert", "!", "audioresample", "!",
                f"audio/x-raw,format=F32LE,rate={rate},channels=1", "!", "fdsink", "fd=1"]
    raise OSError("neither PipeWire's tools (pw-play, pw-record) nor GStreamer are installed")


# ---------------------------------------------------------------- speaking


class Mouth:
    """One thread makes the speech, another plays it, so there is no gap between sentences."""

    def __init__(self):
        self.generation = 0
        self._jobs = queue.Queue()
        self._audio = queue.Queue()  # (generation, rate, bytes), or None for bytes at the end.
        self._waiting = 0  # Jobs not finished yet.
        self._count = threading.Lock()
        self._ahead = 0  # Seconds made and not played.
        self._player = None
        self._engine = self._loaded = None
        for work in (self._make, self._play):
            threading.Thread(target=work, daemon=True).start()

    def say(self, job):
        with self._count:
            self._waiting += 1
        self._jobs.put(job)

    def prepare(self, tts):
        self._jobs.put({"prepare": True, "tts": tts})

    def quiet(self, generation):
        self.generation = generation
        player = self._player
        if player:
            player.kill()

    def _make(self):
        while True:
            job = self._jobs.get()
            try:
                if "prepare" in job:
                    self._load(job["tts"])
                    continue
                if job["gen"] == self.generation:
                    self._speak(job)
            except Exception as e:  # The rest of the message is still read.
                tell("error", text=f"Could not read this aloud: {e}")
            if "prepare" not in job:
                with self._count:
                    self._waiting -= 1
                    if not self._waiting:
                        self._audio.put((job["gen"], 0, None))

    def _load(self, tts):
        lib = sherpa(tts["runtime"])
        if self._engine and self._loaded == tts["folder"]:
            return lib
        if self._engine:
            lib.SherpaOnnxDestroyOfflineTts(self._engine)
            self._engine = None
        tell("loading", what="voice", on=True)
        try:
            folder = tts["folder"]
            config = Speaker()
            kokoro = config.model.kokoro
            kokoro.model = f"{folder}/{tts['file']}".encode()
            kokoro.voices = f"{folder}/voices.bin".encode()
            kokoro.tokens = f"{folder}/tokens.txt".encode()
            kokoro.lexicon = f"{folder}/lexicon-zh.txt".encode()
            kokoro.length_scale = 1
            config.model.threads = max(2, min(4, (os.cpu_count() or 4) // 2))
            config.model.provider = b"cpu"
            # How Chinese says numbers, dates and phone numbers.
            rules = [f"{folder}/{name}-zh.fst" for name in ("phone", "date", "number")]
            config.fsts = ",".join(rule for rule in rules if os.path.exists(rule)).encode()
            config.sentences = 1
            config.silence_scale = 0.2
            self._engine = lib.SherpaOnnxCreateOfflineTts(ctypes.byref(config))
            if not self._engine:
                raise OSError("the voice model does not load. Delete it in Settings and download it again")
            self._loaded = folder
        finally:
            tell("loading", what="voice", on=False)
        return lib

    def _speak(self, job):
        lib = self._load(job["tts"])
        generation = job["gen"]
        config = Generation(silence_scale=0.2, speed=job["speed"], sid=job["sid"])
        if job["language"] != "zh":
            sentences = phonemes(job["tts"]["runtime"], job["text"], job["voice"])
            if not sentences:
                return
            flat = [p for sentence in sentences for p in sentence]
            config.phonemes = (c_int32 * len(flat))(*flat)
            config.lengths = (c_int32 * len(sentences))(*map(len, sentences))
            config.count = len(sentences)
        rate = lib.SherpaOnnxOfflineTtsSampleRate(self._engine)

        def heard(samples, n, progress, _):
            if generation != self.generation:
                return 0
            self._ahead += n / rate
            self._audio.put((generation, rate, ctypes.string_at(samples, n * 4)))
            while self._ahead > AHEAD_SECONDS and generation == self.generation:
                time.sleep(0.1)
            return int(generation == self.generation)

        callback = OnAudio(heard)
        audio = lib.SherpaOnnxOfflineTtsGenerateWithConfig(self._engine, job["text"].encode(), ctypes.byref(config), callback, None)
        if audio:
            lib.SherpaOnnxDestroyOfflineTtsGeneratedAudio(audio)

    def _play(self):
        until = 0.0  # When what the player has been given is over.
        rate = 0
        while True:
            try:
                # With a player open, wait only as long as it has something to play.
                generation, new_rate, data = self._audio.get(timeout=max(0.02, until - time.monotonic() - 0.1) if self._player else None)
            except queue.Empty:
                until = self._write(bytes(rate // 20 * 4), rate, until)  # Silence: the next sentence is late.
                continue
            if data is not None:
                self._ahead = max(0, self._ahead - len(data) / 4 / new_rate)
            if self._player and (generation != self.generation or self._player.poll() is not None):
                self._close()
                until = 0
            if generation != self.generation:
                continue
            if data is None:
                while time.monotonic() < until + 0.1 and self._audio.empty() and generation == self.generation:
                    time.sleep(0.02)
                if self._audio.empty() and generation == self.generation and not self._waiting:
                    self._close()
                    until = 0
                    tell("spoken", gen=generation)
                continue
            try:
                if not self._player:
                    rate = new_rate
                    self._player = subprocess.Popen(sound_program("play", rate), stdin=subprocess.PIPE,
                                                    stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
                    until = time.monotonic()
                step = rate // 20 * 4
                for start in range(0, len(data), step):  # Small pieces, so stopping takes effect at once.
                    if generation != self.generation:
                        break
                    until = self._write(data[start:start + step], rate, until)
            except OSError as e:
                if generation == self.generation:
                    self.generation += 1
                    reason = self._player.stderr.read().decode(errors="replace").strip().split("\n")[-1] if self._player else e
                    tell("error", text=f"Cannot play sound: {reason or e}")
                    tell("spoken", gen=generation)
                self._close()

    def _write(self, data, rate, until):
        try:
            self._player.stdin.write(data)
            self._player.stdin.flush()
        except (BrokenPipeError, ValueError) as e:
            raise OSError("the player ended") from e
        return max(until, time.monotonic()) + len(data) / 4 / rate

    def _close(self):
        player, self._player = self._player, None
        if player:
            try:
                player.stdin.close()
            except OSError:
                pass
            try:
                player.wait(5)
            except subprocess.TimeoutExpired:
                player.kill()
                player.wait()
            player.stderr.close()


# ---------------------------------------------------------------- listening


def clean(text):
    """Without what Whisper writes for sounds that are not speech, such as "[Music]"."""
    text = " ".join((text or "").split())
    text = re.sub(r"^[\[(*♪].*[\])*♪]$", "", text).strip()
    return text if any(c.isalnum() for c in text) else ""


class Phrases:
    """Cuts what is recorded at the pauses."""

    def __init__(self, lib, detector, done):
        self._lib, self._detector, self._done = lib, detector, done
        self._recent = array.array("f")  # The last minute, from sample number `_first` on.
        self._first = 0
        self._end = 0  # Of the last phrase.

    def add(self, samples):
        self._recent.extend(samples)
        if len(self._recent) > 70 * RATE:
            del self._recent[:10 * RATE]
            self._first += 10 * RATE
        self._lib.SherpaOnnxVoiceActivityDetectorAcceptWaveform(self._detector, samples, len(samples))
        self._take()

    def finish(self):
        self._lib.SherpaOnnxVoiceActivityDetectorFlush(self._detector)
        self._take()

    def _take(self):
        while not self._lib.SherpaOnnxVoiceActivityDetectorEmpty(self._detector):
            segment = self._lib.SherpaOnnxVoiceActivityDetectorFront(self._detector)
            start, n = segment.contents.start, segment.contents.n
            self._lib.SherpaOnnxDestroySpeechSegment(segment)
            self._lib.SherpaOnnxVoiceActivityDetectorPop(self._detector)
            if n >= RATE * 3 // 10:  # Less is a click or a breath, for which Whisper makes up words.
                samples = self._recent[max(start - LEAD, self._end, self._first) - self._first:start + n - self._first]
                self._done((c_float * len(samples)).from_buffer(samples))
            self._end = start + n


class Ears:
    """The microphone is cut into phrases at pauses; each is written down while the next is spoken."""

    def __init__(self):
        self.session = 0
        self._open = False
        self._recorder = None
        self._phrases = queue.Queue()
        self._engine = self._loaded = None
        threading.Thread(target=self._write_down, daemon=True).start()

    def listen(self, session, stt):
        self.session = session
        self._open = True
        self._phrases.put((session, stt, "load"))  # While the user starts to talk.
        threading.Thread(target=self._record, args=(session, stt), daemon=True).start()

    def enough(self):
        self._open = False
        self._end_recorder()

    def forget(self):
        self.session = 0
        self.enough()

    def _end_recorder(self):
        recorder = self._recorder
        if recorder:
            recorder.terminate()

    def _record(self, session, stt):
        lib = detector = None
        try:
            lib = sherpa(stt["runtime"])
            config = Detector(rate=RATE, threads=1, provider=b"cpu")
            config.silero = Silero(stt["vad"].encode(), 0.5, 0.6, 0.25, BLOCK, 25)  # Whisper takes 30 seconds at most.
            detector = lib.SherpaOnnxCreateVoiceActivityDetector(ctypes.byref(config), 60)
            if not detector:
                raise OSError("the speech detector does not load")
            phrases = Phrases(lib, detector, lambda samples: self._phrases.put((session, stt, samples)))
            self._read(phrases, session)
            phrases.finish()
        except Exception as e:
            if session == self.session:
                self.session = 0
                tell("error", text=f"Dictation failed: {e}")
                tell("heard", session=session)
        finally:
            if detector:
                lib.SherpaOnnxDestroyVoiceActivityDetector(detector)
            self._phrases.put((session, stt, None))

    def _read(self, phrases, session):
        self._need_microphone()
        recorder = subprocess.Popen(sound_program("record", RATE), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=subprocess.PIPE, bufsize=0)
        self._recorder = recorder
        try:
            if not self._open or session != self.session:
                return
            pending = b""
            got = False
            told = 0.0
            while session == self.session:
                if not select.select([recorder.stdout], [], [], 4)[0]:
                    raise OSError("the microphone gives no sound")
                data = recorder.stdout.read(BLOCK * 4)
                if not data:
                    if self._open and not got:
                        raise OSError(recorder.stderr.read().decode(errors="replace").strip().split("\n")[-1] or "no microphone")
                    break
                got = True
                pending += data
                while len(pending) >= BLOCK * 4:
                    samples = (c_float * BLOCK).from_buffer_copy(pending)
                    pending = pending[BLOCK * 4:]
                    now = time.monotonic()
                    if now - told > 0.06:
                        told = now
                        # About -60 to -10 dB as 0 to 1.
                        loud = 10 * math.log10(sum(v * v for v in samples) / BLOCK + 1e-10)
                        tell("level", value=round(max(0, min(1, (loud + 60) / 50)), 2))
                    phrases.add(samples)
        finally:
            self._recorder = None
            recorder.kill()
            recorder.wait()
            recorder.stdout.close()
            recorder.stderr.close()
            if session == self.session:
                tell("closed", session=session)

    @staticmethod
    def _need_microphone():
        """PipeWire would wait in silence for one to be plugged in."""
        if os.environ.get("AGENTIC_VOICE_RECORD") or not shutil.which("wpctl"):
            return
        if subprocess.run(["wpctl", "inspect", "@DEFAULT_AUDIO_SOURCE@"], stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL).returncode:
            raise OSError("no microphone found. Connect one, or choose it in the system's sound settings")

    def _write_down(self):
        while True:
            session, stt, samples = self._phrases.get()
            if session != self.session:
                continue
            if samples is None:
                tell("heard", session=session)
                continue
            try:
                lib = self._load(stt)
                if samples == "load" or session != self.session:
                    continue
                stream = lib.SherpaOnnxCreateOfflineStream(self._engine)
                try:
                    lib.SherpaOnnxAcceptWaveformOffline(stream, RATE, samples, len(samples))
                    lib.SherpaOnnxDecodeOfflineStream(self._engine, stream)
                    result = lib.SherpaOnnxGetOfflineStreamResult(stream)
                    text = clean((result.contents.text or b"").decode(errors="replace"))
                    lib.SherpaOnnxDestroyOfflineRecognizerResult(result)
                finally:
                    lib.SherpaOnnxDestroyOfflineStream(stream)
                if text and session == self.session:
                    tell("text", session=session, text=text)
            except Exception as e:
                if session == self.session:
                    self.forget()
                    tell("error", text=f"Dictation failed: {e}")
                    tell("heard", session=session)

    def _load(self, stt):
        lib = sherpa(stt["runtime"])
        key = (stt["encoder"], stt["language"])
        if self._engine and self._loaded == key:
            return lib
        if self._engine:
            lib.SherpaOnnxDestroyOfflineRecognizer(self._engine)
            self._engine = None
        tell("loading", what="dictation", on=True)
        try:
            config = Recognizer()
            config.features.rate, config.features.dim = RATE, 80
            model = config.model
            model.whisper.encoder, model.whisper.decoder = stt["encoder"].encode(), stt["decoder"].encode()
            model.whisper.language = stt["language"].encode()
            model.whisper.task = b"transcribe"
            model.whisper.tail = -1
            model.tokens = stt["tokens"].encode()
            model.threads = max(1, min(4, os.cpu_count() or 1))
            model.provider = b"cpu"
            model.type = b"whisper"
            config.decoding = b"greedy_search"
            self._engine = lib.SherpaOnnxCreateOfflineRecognizer(ctypes.byref(config))
            if not self._engine:
                raise OSError("the dictation model does not load. Delete it in Settings and download it again")
            self._loaded = key
        finally:
            tell("loading", what="dictation", on=False)
        return lib


def main():
    mouth = ears = None
    for line in sys.stdin:
        job = json.loads(line)
        do = job["do"]
        if do in ("say", "prepare", "quiet"):
            mouth = mouth or Mouth()
            if do == "say":
                mouth.generation = max(mouth.generation, job["gen"])
                mouth.say(job)
            elif do == "prepare":
                mouth.prepare(job["tts"])
            else:
                mouth.quiet(job["gen"])
        else:
            ears = ears or Ears()
            if do == "listen":
                ears.listen(job["session"], job["stt"])
            elif do == "enough":
                ears.enough()
            else:
                ears.forget()
    for part in (mouth, ears):  # No sound outlives the window.
        for child in (getattr(part, "_player", None), getattr(part, "_recorder", None)):
            if child:
                child.kill()
    os._exit(0)  # Without waiting for speech that is being made.


if __name__ == "__main__":
    main()
