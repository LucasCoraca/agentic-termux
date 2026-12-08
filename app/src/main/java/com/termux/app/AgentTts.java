package com.termux.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import android.util.Log;

import com.github.csukuangfj.piper.phonemize.PiperPhonemizeKt;
import com.github.csukuangfj.piper.phonemize.PiperPhonemizeResult;
import com.k2fsa.sherpa.onnx.GenerationConfig;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.termux.agent.core.text.LanguageDetector;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * On-device text-to-speech with Kokoro (k2-fsa sherpa-onnx). Models are downloaded on demand
 * into app storage; speech is synthesized sentence by sentence and streamed to an AudioTrack.
 * All state changes are reported on the main thread to {@link Listener}s.
 */
public final class AgentTts {

    private static final String LOG_TAG = "AgentTts";

    public static final class Model {
        public final String id;
        public final String title;
        public final String modelFile;
        public final int sizeMb;

        Model(String id, String title, String modelFile, int sizeMb) {
            this.id = id;
            this.title = title;
            this.modelFile = modelFile;
            this.sizeMb = sizeMb;
        }

        public String url() {
            return "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" + id + ".tar.bz2";
        }
    }

    public static final Model[] MODELS = {
            new Model("kokoro-int8-multi-lang-v1_0", "Kokoro v1.0 multilingual · int8 (recommended)", "model.int8.onnx", 132),
            new Model("kokoro-multi-lang-v1_0", "Kokoro v1.0 multilingual · full precision", "model.onnx", 350),
    };

    /** A spoken language: code (as returned by LanguageDetector), name, default voice, sample. */
    public static final class Language {
        public final String code;
        public final String name;
        public final String defaultVoice;
        public final String sample;

        Language(String code, String name, String defaultVoice, String sample) {
            this.code = code;
            this.name = name;
            this.defaultVoice = defaultVoice;
            this.sample = sample;
        }
    }

    public static final Language[] LANGUAGES = {
            new Language("en", "English", "af_heart", "Hi! I'm %s. This is how I will read the agent's replies in English."),
            new Language("pt", "Português (Brasil)", "pf_dora", "Olá! Eu sou %s. É assim que vou ler as respostas do agente em português."),
            new Language("es", "Español", "ef_dora", "¡Hola! Soy %s. Así leeré las respuestas del agente en español."),
            new Language("fr", "Français", "ff_siwis", "Bonjour ! Je suis %s. Voici comment je lirai les réponses de l'agent en français."),
            new Language("it", "Italiano", "if_sara", "Ciao! Sono %s. Ecco come leggerò le risposte dell'agente in italiano."),
            new Language("hi", "हिन्दी", "hf_alpha", "नमस्ते! मैं %s हूँ। मैं एजेंट के जवाब इस तरह पढ़ूँगी।"),
            new Language("ja", "日本語", "jf_alpha", "こんにちは、%sです。エージェントの返事をこのように読み上げます。"),
            new Language("zh", "中文", "zf_xiaoxiao", "你好，我是%s。我会这样朗读助手的回答。"),
    };

    /**
     * Kokoro v1.0 speakers. The array index is the speaker id (sid); entries are
     * {id, display name, language code, description}.
     */
    public static final String[][] VOICES = {
            {"af_alloy", "Alloy", "en", "American female"},
            {"af_aoede", "Aoede", "en", "American female"},
            {"af_bella", "Bella", "en", "American female"},
            {"af_heart", "Heart", "en", "American female"},
            {"af_jessica", "Jessica", "en", "American female"},
            {"af_kore", "Kore", "en", "American female"},
            {"af_nicole", "Nicole", "en", "American female"},
            {"af_nova", "Nova", "en", "American female"},
            {"af_river", "River", "en", "American female"},
            {"af_sarah", "Sarah", "en", "American female"},
            {"af_sky", "Sky", "en", "American female"},
            {"am_adam", "Adam", "en", "American male"},
            {"am_echo", "Echo", "en", "American male"},
            {"am_eric", "Eric", "en", "American male"},
            {"am_fenrir", "Fenrir", "en", "American male"},
            {"am_liam", "Liam", "en", "American male"},
            {"am_michael", "Michael", "en", "American male"},
            {"am_onyx", "Onyx", "en", "American male"},
            {"am_puck", "Puck", "en", "American male"},
            {"am_santa", "Santa", "en", "American male"},
            {"bf_alice", "Alice", "en", "British female"},
            {"bf_emma", "Emma", "en", "British female"},
            {"bf_isabella", "Isabella", "en", "British female"},
            {"bf_lily", "Lily", "en", "British female"},
            {"bm_daniel", "Daniel", "en", "British male"},
            {"bm_fable", "Fable", "en", "British male"},
            {"bm_george", "George", "en", "British male"},
            {"bm_lewis", "Lewis", "en", "British male"},
            {"ef_dora", "Dora", "es", "Spanish female"},
            {"em_alex", "Alex", "es", "Spanish male"},
            {"ff_siwis", "Siwis", "fr", "French female"},
            {"hf_alpha", "Alpha", "hi", "Hindi female"},
            {"hf_beta", "Beta", "hi", "Hindi female"},
            {"hm_omega", "Omega", "hi", "Hindi male"},
            {"hm_psi", "Psi", "hi", "Hindi male"},
            {"if_sara", "Sara", "it", "Italian female"},
            {"im_nicola", "Nicola", "it", "Italian male"},
            {"jf_alpha", "Alpha", "ja", "Japanese female"},
            {"jf_gongitsune", "Gongitsune", "ja", "Japanese female"},
            {"jf_nezumi", "Nezumi", "ja", "Japanese female"},
            {"jf_tebukuro", "Tebukuro", "ja", "Japanese female"},
            {"jm_kumo", "Kumo", "ja", "Japanese male"},
            {"pf_dora", "Dora", "pt", "Brazilian Portuguese female"},
            {"pm_alex", "Alex", "pt", "Brazilian Portuguese male"},
            {"pm_santa", "Santa", "pt", "Brazilian Portuguese male"},
            {"zf_xiaobei", "Xiaobei", "zh", "Chinese female"},
            {"zf_xiaoni", "Xiaoni", "zh", "Chinese female"},
            {"zf_xiaoxiao", "Xiaoxiao", "zh", "Chinese female"},
            {"zf_xiaoyi", "Xiaoyi", "zh", "Chinese female"},
            {"zm_yunjian", "Yunjian", "zh", "Chinese male"},
            {"zm_yunxi", "Yunxi", "zh", "Chinese male"},
            {"zm_yunxia", "Yunxia", "zh", "Chinese male"},
            {"zm_yunyang", "Yunyang", "zh", "Chinese male"},
            {"em_santa", "Santa", "es", "Spanish male"},
    };

    public static final String DEFAULT_MODEL = MODELS[0].id;
    /** TTS_LANGUAGE value meaning "detect from the text". */
    public static final String LANGUAGE_AUTO = "auto";

    public interface Listener {
        /** Download/install progress, speaking state or errors changed. Main thread. */
        void onTtsStateChanged();
    }

    private static AgentTts sInstance;

    public static synchronized AgentTts get(Context context) {
        if (sInstance == null) {
            sInstance = new AgentTts(context.getApplicationContext());
        }
        return sInstance;
    }

    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final List<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService mSpeechWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-tts");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY + 1);
        return t;
    });
    private final ExecutorService mDownloadWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-tts-download");
        t.setDaemon(true);
        return t;
    });
    /** Bumped by stop(); queued or running speech with an older generation is dropped. */
    private final AtomicInteger mGeneration = new AtomicInteger();
    private final AtomicInteger mQueued = new AtomicInteger();

    // Download state (read on main thread).
    private volatile String mDownloadingId;
    private volatile long mDownloadedBytes;
    private volatile long mDownloadTotal;
    private volatile boolean mInstalling;
    private volatile String mError;

    // Speech state.
    private volatile boolean mSpeaking;
    private volatile Object mSpeakingKey;
    private volatile boolean mLoadingEngine;

    // Synthesis worker only.
    private OfflineTts mTts;
    private String mLoadedModelId;

    // Playback thread only (mTrack is also read by stop() to mute it).
    private volatile AudioTrack mTrack;
    private long mFramesWritten;
    private AudioFocusRequest mFocusRequest;
    private long mSessionStart;
    private boolean mFirstAudioLogged;

    /**
     * Synthesis and playback run on separate threads: the synthesizer queues each sentence's
     * audio here as soon as it is generated and moves straight on to the next sentence, while
     * the player keeps the AudioTrack fed. (Writing from the synthesis thread blocked it until
     * the sentence had nearly finished playing, so every sentence boundary left a gap as long as
     * the next sentence's synthesis.)
     */
    private final LinkedBlockingQueue<Pcm> mPcm = new LinkedBlockingQueue<>();
    /** Samples queued but not yet handed to the AudioTrack; caps how far synthesis runs ahead. */
    private final AtomicLong mQueuedSamples = new AtomicLong();
    private static final int MAX_AHEAD_SECONDS = 60;

    private static final class Pcm {
        static final int AUDIO = 0, END = 1, RELEASE = 2;
        final int kind;
        final float[] samples;
        final int sampleRate;
        final int generation;

        Pcm(int kind, float[] samples, int sampleRate, int generation) {
            this.kind = kind;
            this.samples = samples;
            this.sampleRate = sampleRate;
            this.generation = generation;
        }
    }

    private AgentTts(Context context) {
        mContext = context;
        Thread player = new Thread(this::playLoop, "agent-tts-play");
        player.setDaemon(true);
        player.setPriority(Thread.MAX_PRIORITY - 1);
        player.start();
    }

    // ---------------------------------------------------------------- listeners / state

    public void addListener(Listener listener) {
        mListeners.add(listener);
    }

    public void removeListener(Listener listener) {
        mListeners.remove(listener);
    }

    private void notifyChanged() {
        mMain.post(() -> {
            for (Listener l : mListeners) {
                l.onTtsStateChanged();
            }
        });
    }

    public boolean isSpeaking() {
        return mSpeaking;
    }

    /** The key passed to {@link #speak} for what is being read now (e.g. a message view). */
    public Object speakingKey() {
        return mSpeaking ? mSpeakingKey : null;
    }

    public boolean isLoadingEngine() {
        return mLoadingEngine;
    }

    /** Last error, cleared when read. */
    public String takeError() {
        String e = mError;
        mError = null;
        return e;
    }

    public static Model model(String id) {
        for (Model m : MODELS) {
            if (m.id.equals(id)) {
                return m;
            }
        }
        return MODELS[0];
    }

    public static int voiceIndex(String voiceId) {
        for (int i = 0; i < VOICES.length; i++) {
            if (VOICES[i][0].equals(voiceId)) {
                return i;
            }
        }
        return -1;
    }

    public static Language language(String code) {
        for (Language l : LANGUAGES) {
            if (l.code.equals(code)) {
                return l;
            }
        }
        return LANGUAGES[0];
    }

    public static String voiceLabel(String voiceId) {
        int i = voiceIndex(voiceId);
        return i < 0 ? voiceId : VOICES[i][1] + " · " + VOICES[i][3];
    }

    /** Voice chosen for a language (falls back to that language's default). */
    public String voiceFor(String languageCode) {
        Language language = language(languageCode);
        String voice = AgentPrefs.get(mContext).getString(AgentPrefs.TTS_VOICE + ":" + language.code, language.defaultVoice);
        int i = voiceIndex(voice);
        return i >= 0 && VOICES[i][2].equals(language.code) ? voice : language.defaultVoice;
    }

    public void setVoiceFor(String languageCode, String voiceId) {
        AgentPrefs.get(mContext).edit().putString(AgentPrefs.TTS_VOICE + ":" + languageCode, voiceId).apply();
    }

    /** "auto" or a fixed language code. */
    public String languageSetting() {
        return AgentPrefs.get(mContext).getString(AgentPrefs.TTS_LANGUAGE, LANGUAGE_AUTO);
    }

    public String selectedModelId() {
        String id = AgentPrefs.get(mContext).getString(AgentPrefs.TTS_MODEL, DEFAULT_MODEL);
        for (Model m : MODELS) {
            if (m.id.equals(id)) {
                return id;
            }
        }
        // A model from an older build (e.g. English-only v0.19): drop its files, use the default.
        if (!mStaleCleanupDone) {
            mStaleCleanupDone = true;
            final String stale = id;
            mDownloadWorker.execute(() -> {
                deleteRecursively(modelDir(stale));
                //noinspection ResultOfMethodCallIgnored
                new File(root(), stale + ".tar.bz2.part").delete();
            });
        }
        return DEFAULT_MODEL;
    }

    private volatile boolean mStaleCleanupDone;

    /** True when the selected model is downloaded and unpacked. */
    public boolean isReady() {
        return isInstalled(selectedModelId());
    }

    // ---------------------------------------------------------------- model files

    private File root() {
        return new File(mContext.getFilesDir(), "tts");
    }

    private File modelDir(String id) {
        return new File(root(), id);
    }

    public boolean isInstalled(String id) {
        return new File(modelDir(id), ".ready").exists();
    }

    public String downloadingId() {
        return mDownloadingId;
    }

    public boolean isInstalling() {
        return mInstalling;
    }

    /** Download progress in [0, 1], or -1 when the size is unknown. */
    public float downloadProgress() {
        long total = mDownloadTotal;
        return total > 0 ? Math.min(1f, mDownloadedBytes / (float) total) : -1f;
    }

    public long downloadedBytes() {
        return mDownloadedBytes;
    }

    public long downloadTotal() {
        return mDownloadTotal;
    }

    /** Downloads (resuming a partial file) and unpacks a model. No-op if one is in progress. */
    public synchronized void download(String id) {
        if (mDownloadingId != null || isInstalled(id)) {
            return;
        }
        Model model = model(id);
        mDownloadingId = model.id;
        mDownloadedBytes = 0;
        mDownloadTotal = 0;
        mInstalling = false;
        notifyChanged();
        mDownloadWorker.execute(() -> {
            try {
                File archive = new File(root(), model.id + ".tar.bz2.part");
                fetch(model.url(), archive);
                mInstalling = true;
                notifyChanged();
                unpack(archive, model);
                //noinspection ResultOfMethodCallIgnored
                archive.delete();
            } catch (Exception e) {
                mError = "Voice download failed: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                mDownloadingId = null;
                mInstalling = false;
                notifyChanged();
            }
        });
    }

    private void fetch(String url, File target) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        target.getParentFile().mkdirs();
        OkHttpClient http = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build();
        long existing = target.exists() ? target.length() : 0;
        Request.Builder request = new Request.Builder().url(url);
        if (existing > 0) {
            request.header("Range", "bytes=" + existing + "-");
        }
        try (Response response = http.newCall(request.build()).execute()) {
            ResponseBody body = response.body();
            if (response.code() == 416) {
                return; // Already complete.
            }
            if (!response.isSuccessful() || body == null) {
                throw new IOException("HTTP " + response.code());
            }
            boolean append = response.code() == 206;
            if (!append) {
                existing = 0;
            }
            long length = body.contentLength();
            mDownloadTotal = length > 0 ? existing + length : -1;
            mDownloadedBytes = existing;
            byte[] buffer = new byte[64 * 1024];
            long lastNotify = 0;
            try (InputStream in = body.byteStream(); OutputStream out = new FileOutputStream(target, append)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    mDownloadedBytes += n;
                    long now = System.currentTimeMillis();
                    if (now - lastNotify > 250) {
                        lastNotify = now;
                        notifyChanged();
                    }
                }
            }
        }
    }

    private void unpack(File archive, Model model) throws IOException {
        File dest = modelDir(model.id);
        File tmp = new File(root(), model.id + ".tmp");
        deleteRecursively(tmp);
        //noinspection ResultOfMethodCallIgnored
        tmp.mkdirs();
        String tmpCanonical = tmp.getCanonicalPath() + File.separator;
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new BZip2CompressorInputStream(
                new BufferedInputStream(new FileInputStream(archive), 256 * 1024)))) {
            TarArchiveEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = tar.getNextTarEntry()) != null) {
                String name = entry.getName();
                // Strip the top-level folder ("kokoro-int8-en-v0_19/...").
                int slash = name.indexOf('/');
                String relative = slash >= 0 ? name.substring(slash + 1) : "";
                if (relative.isEmpty() || entry.isSymbolicLink() || entry.isLink()
                        || relative.startsWith("espeak-ng-data") || relative.startsWith("dict/") || relative.equals("dict")) {
                    continue;
                }
                File out = new File(tmp, relative);
                if (!out.getCanonicalPath().startsWith(tmpCanonical)) {
                    throw new IOException("Unsafe path in archive: " + name);
                }
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    out.mkdirs();
                    continue;
                }
                //noinspection ResultOfMethodCallIgnored
                out.getParentFile().mkdirs();
                try (OutputStream os = new FileOutputStream(out)) {
                    int n;
                    while ((n = tar.read(buffer)) != -1) {
                        os.write(buffer, 0, n);
                    }
                }
            }
        }
        if (!new File(tmp, model.modelFile).exists() || !new File(tmp, "voices.bin").exists()
                || !new File(tmp, "lexicon-zh.txt").exists()) {
            deleteRecursively(tmp);
            throw new IOException("archive is missing model files");
        }
        deleteRecursively(dest);
        if (!tmp.renameTo(dest)) {
            throw new IOException("could not install model");
        }
        //noinspection ResultOfMethodCallIgnored
        new File(dest, ".ready").createNewFile();
    }

    /** Deletes a downloaded model (and any partial download). */
    public void delete(String id) {
        mSpeechWorker.execute(() -> {
            if (id.equals(mLoadedModelId)) {
                releaseEngine();
            }
            deleteRecursively(modelDir(id));
            //noinspection ResultOfMethodCallIgnored
            new File(root(), id + ".tar.bz2.part").delete();
            notifyChanged();
        });
    }

    static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ---------------------------------------------------------------- speech

    /** Stops current speech and reads {@code markdown}, detecting the language per paragraph. */
    public void speak(String markdown, Object key) {
        stop();
        SentenceFeeder feeder = new SentenceFeeder(this, key);
        feeder.feed(markdown);
        feeder.finish();
    }

    /** Reads the sample sentence for a language with its selected voice. */
    public void speakSample(String languageCode) {
        stop();
        Language language = language(languageCode);
        String voice = voiceFor(language.code);
        enqueue(String.format(language.sample, VOICES[voiceIndex(voice)][1]), this, language.code);
    }

    /**
     * Queues {@code text} in {@code languageCode} after what is playing, one sentence per
     * synthesis job so each sentence starts playing as soon as it is ready (the engine returns a
     * whole multi-sentence input in one piece). When nothing is playing yet, a long first sentence
     * is cut at a clause so the first sound comes quickly.
     */
    void enqueue(String text, Object key, String languageCode) {
        final String spoken = cleanForSpeech(text);
        if (spoken.isEmpty() || !containsLetter(spoken)) {
            return;
        }
        boolean starting = !mSpeaking; // stop() clears it; stale jobs may still be counted.
        for (String piece : speechChunks(spoken, starting)) {
            if (containsLetter(piece)) {
                enqueueOne(piece, key, languageCode);
            }
        }
    }

    private static final Pattern SENTENCE_END = Pattern.compile(
            "(?<=[.!?…])[\"'”’)\\]]*\\s+(?=[\"'“‘(\\[]?[\\p{Lu}\\p{N}\\p{Lo}])|(?<=[。！？])");
    private static final Pattern CLAUSE_END = Pattern.compile("[,;:，；：、]\\s+|\\s+[—–]\\s+");
    /** Sentences shorter than this are joined with the next one (keeps prosody natural). */
    private static final int MIN_CHUNK = 24;
    /** A first sentence longer than this is cut at a clause boundary. */
    private static final int FIRST_CHUNK_MAX = 90;

    /** Splits text into sentence-sized synthesis chunks. Visible for tests. */
    static List<String> speechChunks(String text, boolean shortFirst) {
        List<String> out = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String sentence : SENTENCE_END.split(text.trim())) {
            String t = sentence.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (current.length() > 0) {
                current.append(' ');
            }
            current.append(t);
            if (current.length() >= MIN_CHUNK) {
                out.add(current.toString());
                current.setLength(0);
            }
        }
        if (current.length() > 0) {
            if (!out.isEmpty() && current.length() < MIN_CHUNK) {
                out.set(out.size() - 1, out.get(out.size() - 1) + " " + current);
            } else {
                out.add(current.toString());
            }
        }
        if (shortFirst && !out.isEmpty() && out.get(0).length() > FIRST_CHUNK_MAX) {
            String first = out.get(0);
            java.util.regex.Matcher m = CLAUSE_END.matcher(first);
            int cut = -1;
            while (m.find()) {
                if (m.start() >= MIN_CHUNK) {
                    cut = m.end();
                    break;
                }
            }
            if (cut > 0 && first.length() - cut >= MIN_CHUNK) {
                out.set(0, first.substring(0, cut).trim());
                out.add(1, first.substring(cut).trim());
            }
        }
        return out;
    }

    private void enqueueOne(String spoken, Object key, String languageCode) {
        final int generation = mGeneration.get();
        mQueued.incrementAndGet();
        if (!mSpeaking) {
            mSessionStart = System.currentTimeMillis();
            mFirstAudioLogged = false;
        }
        mSpeaking = true;
        mSpeakingKey = key;
        notifyChanged();
        mSpeechWorker.execute(() -> {
            try {
                if (generation == mGeneration.get()) {
                    synthesize(spoken, languageCode, generation);
                }
            } catch (Throwable t) {
                // Skip just this piece; the rest of the message keeps playing.
                Log.w(LOG_TAG, "speech failed for [" + languageCode + "] " + spoken, t);
                mError = "Speech failed: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                notifyChanged();
            } finally {
                if (mQueued.decrementAndGet() == 0) {
                    endSession(generation);
                }
            }
        });
    }

    private static boolean containsLetter(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetterOrDigit(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** Stops speech immediately and drops anything queued. */
    public void stop() {
        int generation = mGeneration.incrementAndGet();
        AudioTrack track = mTrack;
        if (track != null) {
            try {
                track.setVolume(0f); // Instant silence; the player flushes and releases it.
            } catch (IllegalStateException ignored) {
            }
        }
        mPcm.clear();
        mQueuedSamples.set(0);
        mPcm.offer(new Pcm(Pcm.RELEASE, null, 0, generation));
        if (mSpeaking) {
            mSpeaking = false;
            notifyChanged();
        }
    }

    /**
     * Loads the voice model in the background if it is not loaded yet, so speech that comes
     * soon (e.g. auto-read of a reply that is being generated) starts without the load delay.
     */
    public void prepare() {
        if (mTts != null || !isInstalled(selectedModelId())) {
            return;
        }
        mSpeechWorker.execute(this::ensureEngine);
    }

    /** Releases the model from memory (e.g. after changing model). */
    public void unload() {
        stop();
        mSpeechWorker.execute(this::releaseEngine);
    }

    private boolean mPhonemizerReady;

    private void synthesize(String text, String languageCode, int generation) {
        OfflineTts tts = ensureEngine();
        if (tts == null || generation != mGeneration.get()) {
            return;
        }
        String voice = voiceFor(languageCode);
        GenerationConfig config = new GenerationConfig();
        config.setSid(voiceIndex(voice));
        config.setSpeed(AgentPrefs.get(mContext).getFloat(AgentPrefs.TTS_SPEED, 1.0f));
        if (!LanguageDetector.ZH.equals(languageCode)) {
            // espeak-ng phonemes; Chinese uses the model's own lexicon from the plain text.
            int[][] phonemes = phonemize(text, espeakVoice(languageCode, voice));
            if (phonemes == null || phonemes.length == 0) {
                Log.w(LOG_TAG, "no phonemes for [" + languageCode + "] " + text);
                return;
            }
            config.setPhonemeCodepoints(phonemes);
        }
        int sampleRate = tts.sampleRate();
        long start = System.currentTimeMillis();
        AudioCallback callback = new AudioCallback(generation, sampleRate);
        tts.generateWithConfigAndCallback(text, config, callback);
        Log.d(LOG_TAG, "spoke lang=" + languageCode + " voice=" + voice + " samples=" + callback.mSamples
                + String.format(java.util.Locale.ROOT, " peak=%.3f", callback.mPeak)
                + " in " + (System.currentTimeMillis() - start) + "ms: "
                + (text.length() > 60 ? text.substring(0, 60) + "…" : text));
    }

    /**
     * Must be a real class, not a lambda: the sherpa-onnx JNI looks up
     * {@code invoke([F)Ljava/lang/Integer;} on the callback's class, and a desugared Java lambda
     * only has the erased {@code invoke(Object)} bridge, which makes the JNI abort the process.
     */
    private final class AudioCallback implements kotlin.jvm.functions.Function1<float[], Integer> {
        private final int mGenerationId;
        private final int mSampleRate;
        long mSamples;
        float mPeak;

        AudioCallback(int generation, int sampleRate) {
            mGenerationId = generation;
            mSampleRate = sampleRate;
        }

        @Override
        public Integer invoke(float[] samples) {
            if (mGenerationId != mGeneration.get()) {
                return 0; // Stop generating.
            }
            mSamples += samples.length;
            for (float v : samples) {
                mPeak = Math.max(mPeak, Math.abs(v));
            }
            try {
                // Hand the audio to the player and keep synthesizing; only wait if we are
                // a long way ahead of playback (bounds memory on very long messages).
                mQueuedSamples.addAndGet(samples.length);
                mPcm.offer(new Pcm(Pcm.AUDIO, samples, mSampleRate, mGenerationId));
                while (mGenerationId == mGeneration.get()
                        && mQueuedSamples.get() > (long) mSampleRate * MAX_AHEAD_SECONDS) {
                    Thread.sleep(100);
                }
            } catch (Throwable t) {
                // Never let an exception escape into native code (it would abort the process).
                if (t instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                return 0;
            }
            return mGenerationId == mGeneration.get() ? 1 : 0;
        }
    }

    private int[][] phonemize(String text, String espeakVoice) {
        if (!mPhonemizerReady) {
            PiperPhonemizeKt.piperPhonemizeInitialize(mContext);
            mPhonemizerReady = true;
        }
        PiperPhonemizeResult result = PiperPhonemizeKt.piperPhonemizeText(text, espeakVoice);
        if (result == null) {
            throw new IllegalStateException("could not phonemize text (espeak voice \"" + espeakVoice + "\")");
        }
        try {
            int n = result.getNumSentences();
            int[][] out = new int[n][];
            for (int i = 0; i < n; i++) {
                out[i] = result.getPhonemes(i);
            }
            return out;
        } finally {
            result.close();
        }
    }

    /**
     * espeak-ng voice for a language; British voices (bf_/bm_) get British English. Names must
     * match files under espeak-ng-data/lang (e.g. "fr", not "fr-fr"), or phonemizing fails.
     */
    static String espeakVoice(String languageCode, String voice) {
        switch (languageCode) {
            case LanguageDetector.EN: return voice.startsWith("b") ? "en" : "en-us"; // espeak "en" is British
            case LanguageDetector.PT: return "pt-br";
            case LanguageDetector.FR: return "fr";
            case LanguageDetector.ES: return "es";
            case LanguageDetector.IT: return "it";
            case LanguageDetector.HI: return "hi";
            case LanguageDetector.JA: return "ja";
            default: return "en-us";
        }
    }

    private OfflineTts ensureEngine() {
        String id = selectedModelId();
        if (mTts != null && id.equals(mLoadedModelId)) {
            return mTts;
        }
        releaseEngine();
        if (!isInstalled(id)) {
            mError = "Download a voice model in Settings first";
            return null;
        }
        mLoadingEngine = true;
        notifyChanged();
        try {
            Model model = model(id);
            File dir = modelDir(id);
            OfflineTtsKokoroModelConfig kokoro = new OfflineTtsKokoroModelConfig();
            kokoro.setModel(new File(dir, model.modelFile).getAbsolutePath());
            kokoro.setVoices(new File(dir, "voices.bin").getAbsolutePath());
            kokoro.setTokens(new File(dir, "tokens.txt").getAbsolutePath());
            kokoro.setLexicon(new File(dir, "lexicon-zh.txt").getAbsolutePath());
            OfflineTtsModelConfig modelConfig = new OfflineTtsModelConfig();
            modelConfig.setKokoro(kokoro);
            modelConfig.setNumThreads(Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
            modelConfig.setDebug(false);
            modelConfig.setProvider("cpu");
            OfflineTtsConfig config = new OfflineTtsConfig();
            config.setModel(modelConfig);
            // Chinese number/date/phone normalization; only used on the plain-text (Chinese) path.
            StringBuilder fsts = new StringBuilder();
            for (String fst : new String[]{"phone-zh.fst", "date-zh.fst", "number-zh.fst"}) {
                File f = new File(dir, fst);
                if (f.exists()) {
                    fsts.append(fsts.length() > 0 ? "," : "").append(f.getAbsolutePath());
                }
            }
            config.setRuleFsts(fsts.toString());
            config.setMaxNumSentences(1); // One sentence per callback: speech starts sooner.
            mTts = new OfflineTts(null, config);
            mLoadedModelId = id;
            return mTts;
        } catch (Throwable t) {
            // e.g. UnsatisfiedLinkError on an unsupported ABI, or a corrupt model.
            mError = "Could not load the voice model: " + t.getMessage();
            mTts = null;
            mLoadedModelId = null;
            return null;
        } finally {
            mLoadingEngine = false;
            notifyChanged();
        }
    }

    private void releaseEngine() {
        if (mTts != null) {
            try {
                mTts.release();
            } catch (Throwable ignored) {
            }
        }
        mTts = null;
        mLoadedModelId = null;
    }

    /** Playback thread: plays queued audio in order and closes the session when it runs out. */
    private void playLoop() {
        while (true) {
            Pcm p;
            try {
                p = mPcm.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                switch (p.kind) {
                    case Pcm.AUDIO:
                        mQueuedSamples.addAndGet(-p.samples.length);
                        if (p.generation == mGeneration.get()) {
                            write(p.samples, p.sampleRate, p.generation);
                        }
                        break;
                    case Pcm.END:
                        if (p.generation == mGeneration.get()) {
                            finishSession(p.generation);
                        }
                        break;
                    case Pcm.RELEASE:
                        // After stop(): drop the muted track. New speech opens a fresh one.
                        releaseTrack();
                        abandonFocus();
                        break;
                    default:
                        break;
                }
            } catch (Throwable t) {
                Log.w(LOG_TAG, "playback failed", t);
                mError = "Audio playback failed: " + t.getMessage();
                mGeneration.incrementAndGet();
                mPcm.clear();
                mQueuedSamples.set(0);
                releaseTrack();
                abandonFocus();
                mSpeaking = false;
                mSpeakingKey = null;
                notifyChanged();
            }
        }
    }

    private void write(float[] samples, int sampleRate, int generation) {
        if (mTrack == null || mTrack.getSampleRate() != sampleRate) {
            releaseTrack();
            int min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
            int bufferBytes = Math.max(min, sampleRate / 2 * 4); // ~500 ms
            AudioTrack track = new AudioTrack(
                    new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    bufferBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            mFramesWritten = 0;
            requestFocus();
            track.play();
            mTrack = track;
        }
        if (!mFirstAudioLogged) {
            mFirstAudioLogged = true;
            Log.d(LOG_TAG, "first audio after " + (System.currentTimeMillis() - mSessionStart) + "ms");
        }
        // Small slices so a stop() is noticed quickly even while the buffer is full.
        int chunk = sampleRate / 20;
        for (int offset = 0; offset < samples.length; offset += chunk) {
            if (generation != mGeneration.get()) {
                return;
            }
            int n = Math.min(chunk, samples.length - offset);
            int written = mTrack.write(samples, offset, n, AudioTrack.WRITE_BLOCKING);
            if (written > 0) {
                mFramesWritten += written;
            }
        }
    }

    /** Synthesis worker, when its queue drains: the player finishes once the audio has played. */
    private void endSession(int generation) {
        mPcm.offer(new Pcm(Pcm.END, null, 0, generation));
    }

    /** Playback thread: let the audio finish (unless stopped or more arrives), then release. */
    private void finishSession(int generation) {
        AudioTrack track = mTrack;
        if (track != null) {
            long deadline = System.currentTimeMillis() + 30_000;
            while (generation == mGeneration.get() && mQueued.get() == 0 && mPcm.isEmpty()
                    && (track.getPlaybackHeadPosition() & 0xFFFFFFFFL) < mFramesWritten
                    && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (mQueued.get() > 0 || !mPcm.isEmpty() || generation != mGeneration.get()) {
            return; // More speech arrived while draining (or it was stopped); keep going.
        }
        if (track != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Log.d(LOG_TAG, "session done in " + (System.currentTimeMillis() - mSessionStart) + "ms, "
                    + (mFramesWritten * 1000 / Math.max(1, track.getSampleRate())) + "ms of audio, underruns="
                    + track.getUnderrunCount());
        }
        releaseTrack();
        abandonFocus();
        mSpeaking = false;
        mSpeakingKey = null;
        notifyChanged();
    }

    private void releaseTrack() {
        AudioTrack track = mTrack;
        mTrack = null;
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.stop();
            } catch (IllegalStateException ignored) {
            }
            track.release();
        }
        mFramesWritten = 0;
    }

    @SuppressWarnings("deprecation")
    private void requestFocus() {
        AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .build();
            am.requestAudioFocus(mFocusRequest);
        } else {
            am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
        }
    }

    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (mFocusRequest != null) {
                am.abandonAudioFocusRequest(mFocusRequest);
                mFocusRequest = null;
            }
        } else {
            am.abandonAudioFocus(null);
        }
    }

    // ---------------------------------------------------------------- text

    private static final Pattern FENCED_CODE = Pattern.compile("(?s)```.*?(```|$)");
    private static final Pattern IMAGE = Pattern.compile("!\\[([^\\]]*)]\\([^)]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)]\\([^)]*\\)");
    private static final Pattern URL = Pattern.compile("https?://\\S+");
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`]*)`");
    private static final Pattern HEADING = Pattern.compile("(?m)^\\s{0,3}#{1,6}\\s*");
    private static final Pattern LIST_MARK = Pattern.compile("(?m)^\\s*([-*+]|\\d+[.)])\\s+");
    private static final Pattern QUOTE = Pattern.compile("(?m)^\\s*>\\s?");
    private static final Pattern TABLE_RULE = Pattern.compile("(?m)^\\s*\\|?\\s*:?-{3,}.*$");
    private static final Pattern EMPHASIS = Pattern.compile("[*_~]{1,3}");
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]{1,40}>");

    /** Markdown to plain speakable text: drops code blocks, link targets and formatting marks. */
    public static String cleanForSpeech(String markdown) {
        if (markdown == null) {
            return "";
        }
        String t = FENCED_CODE.matcher(markdown).replaceAll(" ");
        t = IMAGE.matcher(t).replaceAll("$1");
        t = LINK.matcher(t).replaceAll("$1");
        t = URL.matcher(t).replaceAll("link");
        t = INLINE_CODE.matcher(t).replaceAll("$1");
        t = HEADING.matcher(t).replaceAll("");
        t = TABLE_RULE.matcher(t).replaceAll("");
        t = LIST_MARK.matcher(t).replaceAll("");
        t = QUOTE.matcher(t).replaceAll("");
        t = HTML_TAG.matcher(t).replaceAll(" ");
        t = EMPHASIS.matcher(t).replaceAll("");
        t = t.replace('|', ',');
        // Emoji and other pictographs (⚓ 🏴‍☠️ ✅) are not spoken.
        t = t.replaceAll("[\\p{So}\\p{Cs}\\p{Sk}\\uFE0F\\u200D]", "");
        // Paragraph breaks become sentence breaks so the voice pauses.
        t = t.replaceAll("([^.!?:;,\\s])\\s*\\n\\s*\\n", "$1. ");
        t = t.replaceAll("\\s+", " ").trim();
        return t;
    }

    /**
     * Feeds streamed markdown and hands complete sentences to {@link #enqueue}, skipping fenced
     * code. Call {@link #finish} when the message is complete.
     */
    public static final class SentenceFeeder {
        private final AgentTts mTts;
        private final Object mKey;
        private final StringBuilder mLine = new StringBuilder();
        private final StringBuilder mPending = new StringBuilder();
        private boolean mInFence;
        private final String mFixedLanguage;
        private final LanguageDetector.Tracker mTracker;

        public SentenceFeeder(AgentTts tts, Object key) {
            mTts = tts;
            mKey = key;
            String setting = tts.languageSetting();
            mFixedLanguage = LANGUAGE_AUTO.equals(setting) ? null : setting;
            mTracker = new LanguageDetector.Tracker(LanguageDetector.EN);
        }

        /** Emits each line/paragraph separately so the language can change between them. */
        private void emit(String chunk) {
            for (String line : chunk.split("\n")) {
                emitOne(line);
            }
        }

        private void emitOne(String chunk) {
            String clean = cleanForSpeech(chunk);
            if (clean.isEmpty()) {
                return;
            }
            String language = mFixedLanguage != null ? mFixedLanguage : mTracker.next(clean);
            mTts.enqueue(clean, mKey, language);
        }

        public void feed(String delta) {
            mLine.append(delta);
            int nl;
            while ((nl = mLine.indexOf("\n")) >= 0) {
                String line = mLine.substring(0, nl + 1);
                mLine.delete(0, nl + 1);
                if (line.trim().startsWith("```")) {
                    mInFence = !mInFence;
                    continue;
                }
                if (!mInFence) {
                    mPending.append(line);
                }
            }
            if (!mInFence && !mLine.toString().trim().startsWith("`")) {
                int cut = lastSentenceEnd(mLine);
                if (cut > 0) {
                    mPending.append(mLine, 0, cut);
                    mLine.delete(0, cut);
                }
            }
            int cut = lastSentenceEnd(mPending);
            if (cut >= 24 || (cut > 0 && mPending.indexOf("\n") >= 0)) {
                emit(mPending.substring(0, cut));
                mPending.delete(0, cut);
            }
        }

        public void finish() {
            if (!mInFence && mLine.length() > 0 && !mLine.toString().trim().startsWith("```")) {
                mPending.append(mLine);
            }
            mLine.setLength(0);
            if (mPending.length() > 0) {
                emit(mPending.toString());
                mPending.setLength(0);
            }
            mInFence = false;
        }

        /** Index just after the last sentence end ([.!?] + whitespace, or a newline); 0 if none. */
        static int lastSentenceEnd(CharSequence s) {
            for (int i = s.length() - 1; i > 0; i--) {
                char c = s.charAt(i);
                if (c == '\n' || c == '。' || c == '！' || c == '？') {
                    return i + 1;
                }
                if (Character.isWhitespace(c)) {
                    char p = s.charAt(i - 1);
                    if (p == '.' || p == '!' || p == '?') {
                        return i + 1;
                    }
                }
            }
            return 0;
        }
    }
}
