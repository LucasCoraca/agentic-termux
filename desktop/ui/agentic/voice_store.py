"""Speech models and the program that runs them: what there is, what is downloaded, and fetching it.

Every file has a fixed version and checksum. Nothing is fetched unless `download` is called.
"""
import hashlib
import os
import platform
import shutil
import tarfile
import threading
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

_SHERPA = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
_PIPER = "https://github.com/csukuangfj/piper-phonemize/releases/download/v1.6.1"
_VERSION = "2.0.3"

# (address, sha256, bytes) of each archive.
_RUNTIMES = {
    "x86_64": (
        (f"{_SHERPA}/v{_VERSION}/sherpa-onnx-v{_VERSION}-linux-x64-shared-lib.tar.bz2",
         "898e710a00ae0ed64e82d8696f65e40969e18c65e664b41fa80c52c4d865bd33", 10_072_252),
        (f"{_PIPER}/piper-phonemize-v1.6.1-linux-x64-shared-lib.tar.bz2",
         "99ab1f289a05650790ed028c8ce6b9298010ef4f2827eddb4b43e614881d8ccb", 305_661),
    ),
    "aarch64": (
        (f"{_SHERPA}/v{_VERSION}/sherpa-onnx-v{_VERSION}-linux-aarch64-shared-cpu-lib.tar.bz2",
         "e67c22b1d06a20cd5e1577d14be2d80d9be7cf555dc0732b9af3dbc37843a5dc", 12_796_603),
        (f"{_PIPER}/piper-phonemize-v1.6.1-linux-arm64-shared-lib.tar.bz2",
         "57d09cb1fa6b3fa9608e8c8e5825aa960954ae63a3a52aae0b36401b2c6393b6", 300_885),
    ),
}
# The pronunciation data, which is the same for every processor.
_PHONEMES = (f"{_PIPER}/piper-phonemize-jvm-1.6.1.jar",
             "e77997c4872cff3d81f7beaa0c9c04193d7bc9c2c5ebf8aed56058d35ae0a3cc", 9_042_589)
_LIBRARIES = ("libonnxruntime.so", "libsherpa-onnx-c-api.so", "libpiper_phonemize_core.so")

_VAD = (f"{_SHERPA}/asr-models/silero_vad.onnx",
        "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6", 643_854)
_TOKENS = ("b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126", 816_730)


class Voice:
    """A Kokoro model."""
    kind = "tts"

    def __init__(self, id, title, description, file, sha, size):
        self.id, self.title, self.description, self.file = id, title, description, file
        self.archive = (f"{_SHERPA}/tts-models/{id}.tar.bz2", sha, size)
        self.size = size


class Whisper:
    kind = "stt"

    def __init__(self, prefix, title, description, revision, encoder, decoder):
        self.id, self.prefix, self.title, self.description = f"whisper-{prefix}", prefix, title, description
        base = f"https://huggingface.co/csukuangfj/sherpa-onnx-whisper-{prefix}/resolve/{revision}/"
        self.files = {name: (base + name, *check) for name, check in (
            (f"{prefix}-tokens.txt", _TOKENS), (f"{prefix}-encoder.int8.onnx", encoder), (f"{prefix}-decoder.int8.onnx", decoder))}
        self.size = sum(f[2] for f in self.files.values())


VOICES = (
    # First, as PC processors run it about three times as fast as the small one.
    Voice("kokoro-multi-lang-v1_0", "Kokoro v1.0 multilingual · full precision", "8 languages, 54 voices", "model.onnx",
          "60703707bc05ccd48d60e1eb723f38b07d6e474795a0b6a588d7220400e0f7a4", 349_886_476),
    Voice("kokoro-int8-multi-lang-v1_0", "Kokoro v1.0 multilingual · int8",
          "The same voices in a smaller download, but slower: may pause between sentences", "model.int8.onnx",
          "72c347230107ef8a31098ec4d468a605244beef5f1ed00db97efa13518800653", 132_353_410),
)
DICTATION = (
    Whisper("base", "Whisper base", "Fast, good accuracy, 99 languages",
            "bb53ee204431c90d314c1cc08d28d23e5b7927cc",
            ("0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11", 29_120_534),
            ("9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d", 130_672_026)),
    Whisper("tiny", "Whisper tiny", "Fastest, less accurate",
            "65176e2deb88badc814a94058666cadccc29b61c",
            ("d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434", 12_937_772),
            ("d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925", 89_855_401)),
    Whisper("small", "Whisper small", "More accurate, about 3× slower than base",
            "8f3c18b358db4d1f2fc1eae49d75cd20989e4309",
            ("4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9", 112_442_483),
            ("acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee", 262_226_114)),
    Whisper("turbo", "Whisper large-v3 turbo", "Most accurate; slower, needs about 2 GB of free memory",
            "2ca6ff69fc878651b770880507669577ac41c2ff",
            ("b02dcdf54f348741e93fe732b67d933c8dcb6735655f710640143081db38878b", 674_716_297),
            ("20accd02388482eb3a46bd615631adfdc85e1eb2c7db9ea3f02a40ffe6b81547", 361_080_764)),
)


def find(models, id):
    return next((m for m in models if m.id == id), models[0])


class Cancelled(Exception):
    pass


class Store:
    """The files under one folder. `changed` is called from the download's thread."""

    def __init__(self, root, changed=lambda: None):
        self.root = Path(root)
        self._changed = changed
        self._cancel = threading.Event()
        self.downloading = None  # The model being fetched.
        self.done = self.total = 0  # Its bytes.
        self.installing = False
        self.error = None

    # ---------------------------------------------------------------- what is there

    @property
    def runtime(self):
        return self.root / f"runtime-{_VERSION}"

    @property
    def vad(self):
        return self.root / "silero_vad.onnx"

    def folder(self, model):
        return self.root / model.id

    def supported(self):
        return platform.machine() in _RUNTIMES

    def installed(self, model):
        return (self.folder(model) / ".ready").exists() and (self.runtime / ".ready").exists()

    def missing_bytes(self, model):
        """What a download of it would fetch, with the parts other models already brought left out."""
        return sum(size for *_, size in self._parts(model))

    def _runtime_parts(self):
        if (self.runtime / ".ready").exists() or not self.supported():
            return []
        return [*_RUNTIMES[platform.machine()], _PHONEMES]

    def _parts(self, model):
        parts = self._runtime_parts()
        if model.kind == "tts":
            return parts if (self.folder(model) / ".ready").exists() else parts + [model.archive]
        if not self.vad.exists():
            parts.append(_VAD)
        return parts + [part for name, part in model.files.items() if not (self.folder(model) / name).exists()]

    def delete(self, model):
        shutil.rmtree(self.folder(model), ignore_errors=True)
        for *_, sha, _ in ([model.archive] if model.kind == "tts" else model.files.values()):
            self._partial(sha).unlink(missing_ok=True)
        if not any((self.folder(m) / ".ready").exists() for m in VOICES + DICTATION):
            shutil.rmtree(self.runtime, ignore_errors=True)  # Nothing left to run.
            self.vad.unlink(missing_ok=True)
        self._changed()

    # ---------------------------------------------------------------- fetching

    def download(self, model):
        """Starts fetching a model and what it needs. A download broken off goes on where it was."""
        if self.downloading or self.installed(model):
            return
        self.downloading, self.error, self.installing = model, None, False
        self.done, self.total = 0, self.missing_bytes(model)
        self._cancel.clear()
        threading.Thread(target=self._download, args=(model,), daemon=True).start()
        self._changed()

    def cancel(self):
        self._cancel.set()

    def _download(self, model):
        try:
            if not self.supported():
                raise OSError(f"speech does not run on this kind of processor ({platform.machine()})")
            self.root.mkdir(parents=True, exist_ok=True)
            archives = self._runtime_parts()
            if archives:
                files = [self._fetch(part) for part in archives]
                self._install(self.runtime, lambda folder: self._unpack_runtime(files, folder))
                for file in files:
                    file.unlink()
            folder = self.folder(model)
            if model.kind == "tts":
                if not (folder / ".ready").exists():
                    archive = self._fetch(model.archive)
                    self._install(folder, lambda target: self._unpack_voice(archive, target, model))
                    archive.unlink()
            else:
                if not self.vad.exists():
                    os.replace(self._fetch(_VAD), self.vad)
                folder.mkdir(exist_ok=True)
                for name, part in model.files.items():
                    if not (folder / name).exists():
                        os.replace(self._fetch(part), folder / name)
                (folder / ".ready").touch()
        except Cancelled:
            pass
        except Exception as e:  # Whatever it was, the user gets to know and can try again.
            reason = getattr(e, "reason", None) if isinstance(e, urllib.error.URLError) else None
            self.error = f"Download failed: {reason or e}"
        finally:
            self.downloading, self.installing = None, False
            self._changed()

    def _partial(self, sha):
        return self.root / f"{sha[:16]}.part"

    def _open(self, url, start):
        request = urllib.request.Request(url, headers={"Range": f"bytes={start}-"} if start else {})
        return urllib.request.urlopen(request, timeout=60)

    def _fetch(self, part):
        """The checked file, still under its temporary name."""
        url, sha, size = part
        target = self._partial(sha)
        have = target.stat().st_size if target.exists() else 0
        base = self.done
        if have < size:
            with self._open(url, have) as response:
                if have and response.status != 206:
                    have = 0  # The server starts over.
                with open(target, "ab" if have else "wb") as out:
                    while block := response.read(256 * 1024):
                        if self._cancel.is_set():
                            raise Cancelled
                        out.write(block)
                        have += len(block)
                        self.done = base + have
                        self._changed()
                        if have > size:
                            break
        if have < size:
            raise OSError("the connection was lost. Try again to go on where it stopped")
        with open(target, "rb") as file:
            if hashlib.file_digest(file, "sha256").hexdigest() != sha:
                target.unlink()
                raise OSError(f"{url.rsplit('/', 1)[1]} is not the expected file and was deleted")
        self.done = base + size
        return target

    def _install(self, folder, fill):
        """All or nothing: the folder only gets its name when it is complete."""
        self.installing = True
        self._changed()
        new = folder.with_name(folder.name + ".new")
        shutil.rmtree(new, ignore_errors=True)
        new.mkdir()
        fill(new)
        (new / ".ready").touch()
        shutil.rmtree(folder, ignore_errors=True)
        new.rename(folder)
        self.installing = False

    @staticmethod
    def _unpack_runtime(files, folder):
        for file in files:
            if zipfile.is_zipfile(file):
                with zipfile.ZipFile(file) as archive:
                    prefix = "piper-phonemize/"
                    for entry in archive.infolist():
                        if entry.filename.startswith(prefix + "espeak-ng-data/") and not entry.is_dir():
                            entry.filename = entry.filename[len(prefix):]
                            archive.extract(entry, folder)  # Which keeps names inside the folder.
            else:
                with tarfile.open(file) as archive:
                    for entry in archive:
                        name = os.path.basename(entry.name)
                        if entry.isfile() and name in _LIBRARIES:
                            with archive.extractfile(entry) as source, open(folder / name, "wb") as out:
                                shutil.copyfileobj(source, out)
        missing = [name for name in (*_LIBRARIES, "espeak-ng-data") if not (folder / name).exists()]
        if missing:
            raise OSError("the archive has no " + ", ".join(missing))

    def _unpack_voice(self, archive_file, folder, model):
        with tarfile.open(archive_file) as archive:
            for entry in archive:
                name = entry.name.removeprefix("./").partition("/")[2]
                # Chinese is read from the word list and everything else through the phonemes.
                if not entry.isfile() or name.startswith(("espeak-ng-data", "dict/")):
                    continue
                if self._cancel.is_set():
                    raise Cancelled
                archive.extract(entry.replace(name=name, deep=False), folder, filter="data")
        for name in (model.file, "voices.bin", "tokens.txt", "lexicon-zh.txt"):
            if not (folder / name).exists():
                raise OSError(f"the archive has no {name}")
