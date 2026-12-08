package com.termux.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * On-device dictation with Whisper (sherpa-onnx). The microphone is cut into utterances by
 * Silero VAD at natural pauses; each utterance is transcribed while the user keeps talking, so
 * text shows up phrase by phrase instead of only at the end. Nothing leaves the device.
 */
public final class AgentStt {

    private static final String LOG_TAG = "AgentStt";
    private static final int SAMPLE_RATE = 16000;
    private static final String VAD_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx";
    private static final long VAD_BYTES = 643_854;

    public static final class Model {
        public final String id;
        /** File prefix in the Hugging Face repo csukuangfj/sherpa-onnx-whisper-&lt;prefix&gt;. */
        final String prefix;
        public final String title;
        public final String description;
        public final int sizeMb;

        Model(String id, String prefix, String title, String description, int sizeMb) {
            this.id = id;
            this.prefix = prefix;
            this.title = title;
            this.description = description;
            this.sizeMb = sizeMb;
        }

        String url(String file) {
            return "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-" + prefix + "/resolve/main/" + file;
        }

        String encoder() {
            return prefix + "-encoder.int8.onnx";
        }

        String decoder() {
            return prefix + "-decoder.int8.onnx";
        }

        String tokens() {
            return prefix + "-tokens.txt";
        }
    }

    public static final Model[] MODELS = {
            new Model("whisper-base", "base", "Whisper base (recommended)",
                    "Fast, good accuracy, 99 languages", 151),
            new Model("whisper-tiny", "tiny", "Whisper tiny",
                    "Fastest, less accurate", 97),
            new Model("whisper-small", "small", "Whisper small",
                    "More accurate, about 3× slower than base", 357),
            new Model("whisper-turbo", "turbo", "Whisper large-v3 turbo",
                    "Most accurate; slow on phones, needs ~2 GB free RAM", 987),
    };

    public static final String DEFAULT_MODEL = MODELS[0].id;
    public static final String LANGUAGE_AUTO = "auto";

    /** Dictation languages (Whisper codes); Whisper itself knows ~99. */
    public static final String[][] LANGUAGES = {
            {"en", "English"}, {"pt", "Português"}, {"es", "Español"}, {"fr", "Français"},
            {"it", "Italiano"}, {"de", "Deutsch"}, {"nl", "Nederlands"}, {"pl", "Polski"},
            {"ru", "Русский"}, {"uk", "Українська"}, {"tr", "Türkçe"}, {"ar", "العربية"},
            {"hi", "हिन्दी"}, {"ja", "日本語"}, {"ko", "한국어"}, {"zh", "中文"},
    };

    public enum State { IDLE, LISTENING, FINISHING }

    public interface Listener {
        /** State, download progress or an error changed. Main thread. */
        void onSttStateChanged();

        /** A transcribed phrase. Main thread. */
        void onSttText(String text);
    }

    private static AgentStt sInstance;

    public static synchronized AgentStt get(Context context) {
        if (sInstance == null) {
            sInstance = new AgentStt(context.getApplicationContext());
        }
        return sInstance;
    }

    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final List<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService mRecognizeWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-stt");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService mDownloadWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-stt-download");
        t.setDaemon(true);
        return t;
    });

    /** Bumped by cancel(); results of an older session are dropped. */
    private final AtomicInteger mSession = new AtomicInteger();
    private final AtomicInteger mPending = new AtomicInteger();

    private volatile State mState = State.IDLE;
    private volatile boolean mRecording;
    private volatile boolean mLoading;
    private volatile float mLevel;
    private volatile String mError;
    private Thread mRecordThread;

    private volatile String mDownloadingId;
    private volatile long mDownloadedBytes;
    private volatile long mDownloadTotal;

    // Recognizer thread only.
    private OfflineRecognizer mRecognizer;
    private String mLoadedKey;

    private AgentStt(Context context) {
        mContext = context;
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
                l.onSttStateChanged();
            }
        });
    }

    public State state() {
        return mState;
    }

    /** Whisper is being loaded into memory (first use, or after changing model). */
    public boolean isLoading() {
        return mLoading;
    }

    /** Microphone level in [0, 1] while listening. */
    public float level() {
        return mLevel;
    }

    /** Phrases recorded but not transcribed yet. */
    public int pending() {
        return mPending.get();
    }

    public String takeError() {
        String e = mError;
        mError = null;
        return e;
    }

    // ---------------------------------------------------------------- settings

    public static Model model(String id) {
        for (Model m : MODELS) {
            if (m.id.equals(id)) {
                return m;
            }
        }
        return MODELS[0];
    }

    public String selectedModelId() {
        return model(AgentPrefs.get(mContext).getString(AgentPrefs.STT_MODEL, DEFAULT_MODEL)).id;
    }

    public void selectModel(String id) {
        AgentPrefs.get(mContext).edit().putString(AgentPrefs.STT_MODEL, model(id).id).apply();
        notifyChanged();
    }

    public String languageSetting() {
        return AgentPrefs.get(mContext).getString(AgentPrefs.STT_LANGUAGE, LANGUAGE_AUTO);
    }

    public static String languageName(String code) {
        for (String[] l : LANGUAGES) {
            if (l[0].equals(code)) {
                return l[1];
            }
        }
        return code;
    }

    // ---------------------------------------------------------------- model files

    private File root() {
        return new File(mContext.getFilesDir(), "stt");
    }

    private File modelDir(String id) {
        return new File(root(), id);
    }

    private File vadFile() {
        return new File(root(), "silero_vad.onnx");
    }

    public boolean isInstalled(String id) {
        return new File(modelDir(id), ".ready").exists() && vadFile().exists();
    }

    public boolean isReady() {
        return isInstalled(selectedModelId());
    }

    public String downloadingId() {
        return mDownloadingId;
    }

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

    /** Downloads a model (int8 encoder + decoder + tokens) and the VAD; resumes partial files. */
    public synchronized void download(String id) {
        if (mDownloadingId != null || isInstalled(id)) {
            return;
        }
        final Model model = model(id);
        mDownloadingId = model.id;
        mDownloadedBytes = 0;
        mDownloadTotal = model.sizeMb * 1_048_576L + VAD_BYTES;
        notifyChanged();
        mDownloadWorker.execute(() -> {
            try {
                File dir = modelDir(model.id);
                long done = 0;
                if (!vadFile().exists()) {
                    done += fetch(VAD_URL, vadFile(), done);
                } else {
                    done += vadFile().length();
                }
                for (String file : new String[]{model.tokens(), model.encoder(), model.decoder()}) {
                    File target = new File(dir, file);
                    done += target.exists() ? target.length() : fetch(model.url(file), target, done);
                    mDownloadedBytes = done;
                }
                if (!new File(dir, ".ready").createNewFile() && !new File(dir, ".ready").exists()) {
                    throw new IOException("cannot write to " + dir);
                }
            } catch (Exception e) {
                mError = "Dictation model download failed: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                mDownloadingId = null;
                notifyChanged();
            }
        });
    }

    /** Downloads {@code url} to {@code target} via a resumable .part file; returns its size. */
    private long fetch(String url, File target, long base) throws IOException {
        File part = new File(target.getPath() + ".part");
        //noinspection ResultOfMethodCallIgnored
        target.getParentFile().mkdirs();
        OkHttpClient http = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build();
        long existing = part.exists() ? part.length() : 0;
        Request.Builder request = new Request.Builder().url(url);
        if (existing > 0) {
            request.header("Range", "bytes=" + existing + "-");
        }
        try (Response response = http.newCall(request.build()).execute()) {
            ResponseBody body = response.body();
            if (response.code() != 416) {
                if (!response.isSuccessful() || body == null) {
                    throw new IOException("HTTP " + response.code() + " for " + target.getName());
                }
                boolean append = response.code() == 206;
                if (!append) {
                    existing = 0;
                }
                mDownloadedBytes = base + existing;
                byte[] buffer = new byte[64 * 1024];
                long lastNotify = 0;
                try (InputStream in = body.byteStream(); OutputStream out = new FileOutputStream(part, append)) {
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
        if (!part.renameTo(target)) {
            throw new IOException("cannot write " + target);
        }
        return target.length();
    }

    public void delete(String id) {
        if (id.equals(mLoadedKeyModel())) {
            mRecognizeWorker.execute(this::releaseRecognizer);
        }
        AgentTts.deleteRecursively(modelDir(id));
        notifyChanged();
    }

    private String mLoadedKeyModel() {
        String key = mLoadedKey;
        return key == null ? null : key.substring(0, key.indexOf('|'));
    }

    // ---------------------------------------------------------------- dictation

    /**
     * Starts listening. The caller must hold RECORD_AUDIO and should check {@link #isReady()}.
     * Returns false if already running.
     */
    public synchronized boolean start() {
        if (mState != State.IDLE || !isReady()) {
            return false;
        }
        final int session = mSession.incrementAndGet();
        mRecording = true;
        mState = State.LISTENING;
        mLevel = 0;
        notifyChanged();
        // Load Whisper while the user starts talking.
        mRecognizeWorker.execute(() -> {
            if (session == mSession.get()) {
                ensureRecognizer();
            }
        });
        mRecordThread = new Thread(() -> record(session), "agent-stt-mic");
        mRecordThread.start();
        return true;
    }

    /** Stops the microphone; phrases already spoken are still transcribed. */
    public synchronized void stop() {
        if (mState == State.LISTENING) {
            mRecording = false;
            mState = State.FINISHING;
            notifyChanged();
        }
    }

    /** Stops and drops anything not transcribed yet. */
    public synchronized void cancel() {
        mSession.incrementAndGet();
        mRecording = false;
        if (mState != State.IDLE) {
            mState = State.IDLE;
            mPending.set(0);
            notifyChanged();
        }
    }

    private void record(int session) {
        Vad vad = null;
        AudioRecord recorder = null;
        try {
            vad = createVad();
            int minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuffer, SAMPLE_RATE));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("microphone unavailable");
            }
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("microphone is in use by another app");
            }
            short[] pcm = new short[512];
            float[] samples = new float[512];
            while (mRecording && session == mSession.get()) {
                int n = recorder.read(pcm, 0, pcm.length);
                if (n < 0) {
                    throw new IllegalStateException("microphone read failed (" + n + ")");
                }
                if (n == 0) {
                    continue;
                }
                float[] chunk = n == samples.length ? samples : new float[n];
                double sum = 0;
                for (int i = 0; i < n; i++) {
                    float v = pcm[i] / 32768f;
                    chunk[i] = v;
                    sum += v * v;
                }
                // Map RMS (roughly -60..-10 dBFS) to 0..1 for the UI.
                double db = 10 * Math.log10(sum / n + 1e-10);
                mLevel = (float) Math.max(0, Math.min(1, (db + 60) / 50));
                vad.acceptWaveform(chunk);
                drain(vad, session);
            }
            vad.flush();
            drain(vad, session);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "dictation failed", t);
            mError = "Dictation failed: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            mSession.incrementAndGet();
        } finally {
            if (recorder != null) {
                try {
                    recorder.stop();
                } catch (IllegalStateException ignored) {
                }
                recorder.release();
            }
            if (vad != null) {
                vad.release();
            }
            mLevel = 0;
            synchronized (this) {
                mRecording = false;
                if (mState == State.LISTENING) {
                    mState = State.FINISHING;
                }
            }
            // Finish once the last phrase is transcribed (in order, on the same worker).
            mRecognizeWorker.execute(() -> finishSession(session));
            notifyChanged();
        }
    }

    private void drain(Vad vad, int session) {
        while (!vad.empty()) {
            SpeechSegment segment = vad.front();
            vad.pop();
            final float[] samples = segment.getSamples();
            if (samples.length < SAMPLE_RATE * 3 / 10) {
                continue; // < 0.3 s: a click or breath; Whisper would hallucinate on it.
            }
            mPending.incrementAndGet();
            notifyChanged();
            mRecognizeWorker.execute(() -> {
                try {
                    if (session == mSession.get()) {
                        transcribe(samples, session);
                    }
                } finally {
                    mPending.decrementAndGet();
                    notifyChanged();
                }
            });
        }
    }

    private void finishSession(int session) {
        synchronized (this) {
            if (session == mSession.get() && mState != State.IDLE && !mRecording) {
                mState = State.IDLE;
                mPending.set(0);
            }
        }
        notifyChanged();
    }

    private Vad createVad() {
        SileroVadModelConfig silero = new SileroVadModelConfig();
        silero.setModel(vadFile().getAbsolutePath());
        silero.setThreshold(0.5f);
        silero.setMinSilenceDuration(0.6f); // A pause this long ends a phrase.
        silero.setMinSpeechDuration(0.25f);
        silero.setWindowSize(512);
        silero.setMaxSpeechDuration(25f); // Whisper handles at most 30 s per pass.
        VadModelConfig config = new VadModelConfig();
        config.setSileroVadModelConfig(silero);
        config.setSampleRate(SAMPLE_RATE);
        config.setNumThreads(1);
        config.setProvider("cpu");
        return new Vad(null, config);
    }

    private void transcribe(float[] samples, int session) {
        OfflineRecognizer recognizer = ensureRecognizer();
        if (recognizer == null || session != mSession.get()) {
            return;
        }
        long start = System.currentTimeMillis();
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE);
            recognizer.decode(stream);
            OfflineRecognizerResult result = recognizer.getResult(stream);
            final String text = clean(result.getText());
            Log.d(LOG_TAG, String.format(java.util.Locale.ROOT, "%.1fs audio → %dms lang=%s: %s",
                    samples.length / (float) SAMPLE_RATE, System.currentTimeMillis() - start, result.getLang(), text));
            if (!text.isEmpty() && session == mSession.get()) {
                mMain.post(() -> {
                    if (session == mSession.get()) {
                        for (Listener l : mListeners) {
                            l.onSttText(text);
                        }
                    }
                });
            }
        } finally {
            stream.release();
        }
    }

    /** Drops Whisper's non-speech captions ("[Music]", "(applause)") and stray whitespace. */
    static String clean(String text) {
        if (text == null) {
            return "";
        }
        String t = text.replaceAll("\\s+", " ").trim();
        t = t.replaceAll("^[\\[(*♪].*[\\])*♪]$", "").trim();
        boolean hasLetter = false;
        for (int i = 0; i < t.length() && !hasLetter; i++) {
            hasLetter = Character.isLetterOrDigit(t.charAt(i));
        }
        return hasLetter ? t : "";
    }

    private OfflineRecognizer ensureRecognizer() {
        String id = selectedModelId();
        String language = languageSetting();
        String key = id + "|" + language;
        if (mRecognizer != null && key.equals(mLoadedKey)) {
            return mRecognizer;
        }
        releaseRecognizer();
        if (!isInstalled(id)) {
            mError = "Download a dictation model in Settings first";
            notifyChanged();
            return null;
        }
        mLoading = true;
        notifyChanged();
        try {
            Model model = model(id);
            File dir = modelDir(id);
            OfflineWhisperModelConfig whisper = new OfflineWhisperModelConfig();
            whisper.setEncoder(new File(dir, model.encoder()).getAbsolutePath());
            whisper.setDecoder(new File(dir, model.decoder()).getAbsolutePath());
            whisper.setLanguage(LANGUAGE_AUTO.equals(language) ? "" : language);
            whisper.setTask("transcribe");
            OfflineModelConfig modelConfig = new OfflineModelConfig();
            modelConfig.setWhisper(whisper);
            modelConfig.setTokens(new File(dir, model.tokens()).getAbsolutePath());
            modelConfig.setModelType("whisper");
            modelConfig.setNumThreads(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
            modelConfig.setProvider("cpu");
            modelConfig.setDebug(false);
            OfflineRecognizerConfig config = new OfflineRecognizerConfig();
            config.setModelConfig(modelConfig);
            config.setDecodingMethod("greedy_search");
            mRecognizer = new OfflineRecognizer(null, config);
            mLoadedKey = key;
            return mRecognizer;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "cannot load whisper", t);
            mError = "Could not load the dictation model: " + t.getMessage();
            mRecognizer = null;
            mLoadedKey = null;
            return null;
        } finally {
            mLoading = false;
            notifyChanged();
        }
    }

    private void releaseRecognizer() {
        if (mRecognizer != null) {
            try {
                mRecognizer.release();
            } catch (Throwable ignored) {
            }
            mRecognizer = null;
            mLoadedKey = null;
        }
    }

    /** Frees Whisper's memory (e.g. after changing model). */
    public void unload() {
        mRecognizeWorker.execute(this::releaseRecognizer);
    }
}
