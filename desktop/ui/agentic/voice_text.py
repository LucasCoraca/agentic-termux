"""What to read aloud, and how: Markdown to plain sentences, and which language each one is in.

The same rules as the Android app's AgentTts and LanguageDetector.
"""
import re
import unicodedata

# ---------------------------------------------------------------- languages and voices

# code -> (name, default voice, sample)
LANGUAGES = {
    'en': ('English', 'af_heart',
           "Hi! I'm %s. This is how I will read the agent's replies in English."),
    'pt': ('Português (Brasil)', 'pf_dora',
           'Olá! Eu sou %s. É assim que vou ler as respostas do agente em português.'),
    'es': ('Español', 'ef_dora',
           '¡Hola! Soy %s. Así leeré las respuestas del agente en español.'),
    'fr': ('Français', 'ff_siwis',
           "Bonjour ! Je suis %s. Voici comment je lirai les réponses de l'agent en français."),
    'it': ('Italiano', 'if_sara',
           "Ciao! Sono %s. Ecco come leggerò le risposte dell'agente in italiano."),
    'hi': ('हिन्दी', 'hf_alpha',
           'नमस्ते! मैं %s हूँ। मैं एजेंट के जवाब इस तरह पढ़ूँगी।'),
    'ja': ('日本語', 'jf_alpha',
           'こんにちは、%sです。エージェントの返事をこのように読み上げます。'),
    'zh': ('中文', 'zf_xiaoxiao',
           '你好，我是%s。我会这样朗读助手的回答。'),
}

# Kokoro v1.0 speakers; the position is the speaker's number in the model: (id, name, language, description).
VOICES = (
    ('af_alloy', 'Alloy', 'en', 'American female'),
    ('af_aoede', 'Aoede', 'en', 'American female'),
    ('af_bella', 'Bella', 'en', 'American female'),
    ('af_heart', 'Heart', 'en', 'American female'),
    ('af_jessica', 'Jessica', 'en', 'American female'),
    ('af_kore', 'Kore', 'en', 'American female'),
    ('af_nicole', 'Nicole', 'en', 'American female'),
    ('af_nova', 'Nova', 'en', 'American female'),
    ('af_river', 'River', 'en', 'American female'),
    ('af_sarah', 'Sarah', 'en', 'American female'),
    ('af_sky', 'Sky', 'en', 'American female'),
    ('am_adam', 'Adam', 'en', 'American male'),
    ('am_echo', 'Echo', 'en', 'American male'),
    ('am_eric', 'Eric', 'en', 'American male'),
    ('am_fenrir', 'Fenrir', 'en', 'American male'),
    ('am_liam', 'Liam', 'en', 'American male'),
    ('am_michael', 'Michael', 'en', 'American male'),
    ('am_onyx', 'Onyx', 'en', 'American male'),
    ('am_puck', 'Puck', 'en', 'American male'),
    ('am_santa', 'Santa', 'en', 'American male'),
    ('bf_alice', 'Alice', 'en', 'British female'),
    ('bf_emma', 'Emma', 'en', 'British female'),
    ('bf_isabella', 'Isabella', 'en', 'British female'),
    ('bf_lily', 'Lily', 'en', 'British female'),
    ('bm_daniel', 'Daniel', 'en', 'British male'),
    ('bm_fable', 'Fable', 'en', 'British male'),
    ('bm_george', 'George', 'en', 'British male'),
    ('bm_lewis', 'Lewis', 'en', 'British male'),
    ('ef_dora', 'Dora', 'es', 'Spanish female'),
    ('em_alex', 'Alex', 'es', 'Spanish male'),
    ('ff_siwis', 'Siwis', 'fr', 'French female'),
    ('hf_alpha', 'Alpha', 'hi', 'Hindi female'),
    ('hf_beta', 'Beta', 'hi', 'Hindi female'),
    ('hm_omega', 'Omega', 'hi', 'Hindi male'),
    ('hm_psi', 'Psi', 'hi', 'Hindi male'),
    ('if_sara', 'Sara', 'it', 'Italian female'),
    ('im_nicola', 'Nicola', 'it', 'Italian male'),
    ('jf_alpha', 'Alpha', 'ja', 'Japanese female'),
    ('jf_gongitsune', 'Gongitsune', 'ja', 'Japanese female'),
    ('jf_nezumi', 'Nezumi', 'ja', 'Japanese female'),
    ('jf_tebukuro', 'Tebukuro', 'ja', 'Japanese female'),
    ('jm_kumo', 'Kumo', 'ja', 'Japanese male'),
    ('pf_dora', 'Dora', 'pt', 'Brazilian Portuguese female'),
    ('pm_alex', 'Alex', 'pt', 'Brazilian Portuguese male'),
    ('pm_santa', 'Santa', 'pt', 'Brazilian Portuguese male'),
    ('zf_xiaobei', 'Xiaobei', 'zh', 'Chinese female'),
    ('zf_xiaoni', 'Xiaoni', 'zh', 'Chinese female'),
    ('zf_xiaoxiao', 'Xiaoxiao', 'zh', 'Chinese female'),
    ('zf_xiaoyi', 'Xiaoyi', 'zh', 'Chinese female'),
    ('zm_yunjian', 'Yunjian', 'zh', 'Chinese male'),
    ('zm_yunxi', 'Yunxi', 'zh', 'Chinese male'),
    ('zm_yunxia', 'Yunxia', 'zh', 'Chinese male'),
    ('zm_yunyang', 'Yunyang', 'zh', 'Chinese male'),
    ('em_santa', 'Santa', 'es', 'Spanish male'),
)

_NUMBERS = {voice[0]: i for i, voice in enumerate(VOICES)}


def voice_number(voice):
    return _NUMBERS.get(voice, -1)


def voice_label(voice):
    _, name, _, description = VOICES[_NUMBERS[voice]]
    return f"{name} · {description}"


def espeak_voice(language, voice):
    """espeak-ng's name for a language; British voices get British English, which it calls "en"."""
    if language == "en":
        return "en" if voice.startswith("b") else "en-us"
    return {"pt": "pt-br", "fr": "fr", "es": "es", "it": "it", "hi": "hi", "ja": "ja"}.get(language, "en-us")


# ---------------------------------------------------------------- Markdown to speech

_STEPS = [(re.compile(pattern, flags), new) for pattern, flags, new in (
    (r"```.*?(?:```|$)", re.S, " "),
    (r"!\[([^\]]*)]\([^)]*\)", 0, r"\1"),
    (r"\[([^\]]+)]\([^)]*\)", 0, r"\1"),
    (r"https?://\S+", 0, "link"),
    (r"`([^`]*)`", 0, r"\1"),
    (r"^\s{0,3}#{1,6}\s*", re.M, ""),
    (r"^\s*\|?\s*:?-{3,}.*$", re.M, ""),
    (r"^\s*(?:[-*+]|\d+[.)])\s+", re.M, ""),
    (r"^\s*>\s?", re.M, ""),
    (r"<[^>]{1,40}>", 0, " "),
    (r"[*_~]{1,3}", 0, ""),
)]


def clean(markdown):
    """Plain text to say: without code blocks, link targets, formatting marks and emoji."""
    text = markdown or ""
    for pattern, new in _STEPS:
        text = pattern.sub(new, text)
    text = text.replace("|", ",")
    text = "".join(c for c in text if c not in "\ufe0f\u200d" and unicodedata.category(c) not in ("So", "Cs", "Sk"))
    text = re.sub(r"([^.!?:;,\s])\s*\n\s*\n", r"\1. ", text)  # A pause between paragraphs.
    return re.sub(r"\s+", " ", text).strip()


def has_words(text):
    return any(c.isalnum() for c in text)


_BREAK = re.compile(r"(?<=[.!?…])[\"'”’)\]]*\s+|(?<=[。！？])")
_CLAUSE = re.compile(r"[,;:，；：、]\s+|\s+[—–]\s+")
MIN_CHUNK = 24
FIRST_CHUNK_MAX = 90


def _sentences(text):
    start = 0
    for match in _BREAK.finditer(text):
        end = match.end()
        if match[0]:
            following = text[end:].lstrip("\"'“‘([")[:1] if text[end:end + 1] in "\"'“‘([" else text[end:end + 1]
            # Only before what starts a sentence, so "e.g. this" stays in one piece.
            if not following or not (unicodedata.category(following) in ("Lu", "Lo") or unicodedata.category(following)[0] == "N"):
                continue
        yield text[start:match.start()]
        start = end
    yield text[start:]


def chunks(text, short_first):
    """Sentence-sized pieces, short ones joined. A long first one is cut at a clause, so sound comes sooner."""
    out = []
    current = ""
    for sentence in _sentences(text.strip()):
        sentence = sentence.strip()
        if not sentence:
            continue
        current = f"{current} {sentence}" if current else sentence
        if len(current) >= MIN_CHUNK:
            out.append(current)
            current = ""
    if current:
        if out:
            out[-1] += " " + current
        else:
            out.append(current)
    if short_first and out and len(out[0]) > FIRST_CHUNK_MAX:
        first = out[0]
        cut = next((m.end() for m in _CLAUSE.finditer(first) if m.start() >= MIN_CHUNK), 0)
        if cut and len(first) - cut >= MIN_CHUNK:
            out[:1] = [first[:cut].strip(), first[cut:].strip()]
    return out


def sentence_end(text):
    """Just after the last complete sentence or line; 0 if there is none."""
    for i in range(len(text) - 1, 0, -1):
        c = text[i]
        if c in "\n。！？" or c.isspace() and text[i - 1] in ".!?":
            return i + 1
    return 0


class Feeder:
    """Takes Markdown as it streams in and gives complete sentences to `say(text, language)`."""

    def __init__(self, say, language="auto"):
        self._say = say
        self._language = None if language == "auto" else language
        self._tracker = Tracker("en")
        self._line = ""
        self._pending = ""
        self._in_code = False

    def _emit(self, text):
        for line in text.split("\n"):  # Each may be in another language.
            line = clean(line)
            if line:
                self._say(line, self._language or self._tracker.next(line))

    def feed(self, text):
        self._line += text
        while "\n" in self._line:
            line, self._line = self._line.split("\n", 1)
            if line.strip().startswith("```"):
                self._in_code = not self._in_code
            elif not self._in_code:
                self._pending += line + "\n"
        if not self._in_code and not self._line.strip().startswith("`"):
            cut = sentence_end(self._line)
            self._pending += self._line[:cut]
            self._line = self._line[cut:]
        cut = sentence_end(self._pending)
        if cut >= MIN_CHUNK or cut and "\n" in self._pending:
            text, self._pending = self._pending[:cut], self._pending[cut:]
            self._emit(text)

    def finish(self):
        if not self._in_code and not self._line.strip().startswith("```"):
            self._pending += self._line
        text, self._pending, self._line, self._in_code = self._pending, "", "", False
        self._emit(text)


# ---------------------------------------------------------------- which language

_WORDS = {code: frozenset(words.split()) for code, words in {
    "en": """the and is are of to in that it you this with for was be have has not can will what your i on an as but
        if or they we do does there here which would should it's i'm don't from by at my me so just how
        all these those then than been were any some use run file""",
    "es": """el la los las de que y en un una es por para con no se del lo como más pero sus le ya este esta sí porque
        muy también puedes hay está son al tu usted cuando donde dónde qué cómo estos estas eso esto hola
        gracias aquí ahora entonces puede tiene hacer archivo y""",
    "fr": """le la les de des et est un une du en que qui pas pour dans ce il elle je vous nous sur avec au aux sont
        mais ou cette ne plus être c'est j'ai n'est voici votre vos très aussi fichier peut faire bonjour
        merci ici comme ça""",
    "it": """il lo la gli le di che e è un una per con non del della sono come ma anche questo questa nel alla ho hai
        ci si più perché dei delle degli nella sul puoi può fare ciao grazie qui ora quindi molto essere
        file""",
    "pt": """o a os as de que e é um uma do da dos das em no na para com não por se mais como mas você isso este esta
        são está também muito ao foi ser tem pode nos nas seu sua pelo pela aqui agora então olá obrigado
        fazer arquivo vou já isto estou vamos""",
}.items()}
_MARKS = {
    "ã": {"pt": 1.5}, "õ": {"pt": 1.5}, "ç": {"pt": .6, "fr": .6}, "ñ": {"es": 1.5}, "¿": {"es": 1.5}, "¡": {"es": 1.5},
    "è": {"fr": .5, "it": .5}, "ê": {"fr": .6, "pt": .6}, "â": {"pt": .5, "fr": .5}, "ò": {"it": 1}, "ì": {"it": 1},
    **{c: {"fr": 1} for c in "ùœëïîû"}, **{c: {"es": .3, "pt": .3} for c in "áíóú"},
}
_SCRIPTS = (("LATIN", "latin"), ("CJK", "han"), ("HIRAGANA", "kana"), ("KATAKANA", "kana"), ("DEVANAGARI", "hindi"))


def detect(text):
    """The language of a text, or None when it is too short or could be several."""
    count = dict.fromkeys(("latin", "han", "kana", "hindi", "other"), 0)
    for c in text or "":
        if c.isalpha():
            name = unicodedata.name(c, "")
            count[next((script for start, script in _SCRIPTS if name.startswith(start)), "other")] += 1
    cjk = count["han"] + count["kana"]
    if cjk * 3 >= count["latin"] and cjk >= 2:  # A character says about as much as a short word.
        return "ja" if count["kana"] * 10 >= cjk else "zh"
    if count["hindi"] * 2 >= count["latin"] and count["hindi"] >= 3:
        return "hi"
    if count["latin"] < 8 or count["latin"] < count["other"]:
        return None

    text = text.lower()
    score = dict.fromkeys(_WORDS, 0.0)
    words = [w for w in (w.strip("'") for w in re.findall(r"(?:[^\W\d_]|')+", text)) if w]
    for word in words:
        hits = [code for code, known in _WORDS.items() if word in known]
        for code in hits:  # "de" or "la" say less: several languages have them.
            score[code] += 1 / len(hits)
    for c in text:
        for code, value in _MARKS.get(c, {}).items():
            score[code] += value
    second, first = sorted(score.values())[-2:]
    if first < 1.5 or first < second * 1.25 + .5:
        return "en" if len(words) >= 6 and first == 0 else None
    return max(score, key=score.get)


class Tracker:
    """The language of each piece of a message; unclear ones get that of the message so far."""

    def __init__(self, fallback):
        self._message = fallback
        self._text = ""

    def next(self, text):
        self._text = (self._text + text + " ")[-4000:]
        self._message = detect(self._text) or self._message
        return detect(text) or self._message
