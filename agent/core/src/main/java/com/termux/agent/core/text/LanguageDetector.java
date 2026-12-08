package com.termux.agent.core.text;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Small offline language guesser for text-to-speech. Covers the languages Kokoro speaks:
 * en, es, fr, it, pt, hi, ja, zh. Non-Latin scripts are decided by script; Latin text by
 * function-word and diacritic scores. Returns {@code null} when the text is too short or
 * ambiguous, so callers can fall back to the language of the surrounding message.
 */
public final class LanguageDetector {

    public static final String EN = "en";
    public static final String ES = "es";
    public static final String FR = "fr";
    public static final String IT = "it";
    public static final String PT = "pt";
    public static final String HI = "hi";
    public static final String JA = "ja";
    public static final String ZH = "zh";

    private static final String[] LATIN = {EN, ES, FR, IT, PT};

    private static final Map<String, Set<String>> WORDS = new HashMap<>();

    static {
        WORDS.put(EN, set("the", "and", "is", "are", "of", "to", "in", "that", "it", "you", "this", "with",
                "for", "was", "be", "have", "has", "not", "can", "will", "what", "your", "i", "on", "an", "as",
                "but", "if", "or", "they", "we", "do", "does", "there", "here", "which", "would", "should",
                "it's", "i'm", "don't", "from", "by", "at", "my", "me", "so", "just", "how", "all", "these",
                "those", "then", "than", "been", "were", "any", "some", "use", "run", "file"));
        WORDS.put(ES, set("el", "la", "los", "las", "de", "que", "y", "en", "un", "una", "es", "por", "para",
                "con", "no", "se", "del", "lo", "como", "más", "pero", "sus", "le", "ya", "este", "esta", "sí",
                "porque", "muy", "también", "puedes", "hay", "está", "son", "al", "tu", "usted", "cuando",
                "donde", "dónde", "qué", "cómo", "estos", "estas", "eso", "esto", "hola", "gracias", "aquí",
                "ahora", "entonces", "puede", "tiene", "hacer", "archivo", "y"));
        WORDS.put(FR, set("le", "la", "les", "de", "des", "et", "est", "un", "une", "du", "en", "que", "qui",
                "pas", "pour", "dans", "ce", "il", "elle", "je", "vous", "nous", "sur", "avec", "au", "aux",
                "sont", "mais", "ou", "cette", "ne", "plus", "être", "c'est", "j'ai", "n'est", "voici", "votre",
                "vos", "très", "aussi", "fichier", "peut", "faire", "bonjour", "merci", "ici", "comme", "ça"));
        WORDS.put(IT, set("il", "lo", "la", "gli", "le", "di", "che", "e", "è", "un", "una", "per", "con",
                "non", "del", "della", "sono", "come", "ma", "anche", "questo", "questa", "nel", "alla", "ho",
                "hai", "ci", "si", "più", "perché", "dei", "delle", "degli", "nella", "sul", "puoi", "può",
                "fare", "ciao", "grazie", "qui", "ora", "quindi", "molto", "essere", "file"));
        WORDS.put(PT, set("o", "a", "os", "as", "de", "que", "e", "é", "um", "uma", "do", "da", "dos", "das",
                "em", "no", "na", "para", "com", "não", "por", "se", "mais", "como", "mas", "você", "isso",
                "este", "esta", "são", "está", "também", "muito", "ao", "foi", "ser", "tem", "pode", "nos",
                "nas", "seu", "sua", "pelo", "pela", "aqui", "agora", "então", "olá", "obrigado", "fazer",
                "arquivo", "vou", "já", "isto", "estou", "vamos"));
    }

    private LanguageDetector() {
    }

    private static Set<String> set(String... words) {
        return new HashSet<>(Arrays.asList(words));
    }

    /** Best guess for {@code text}, or {@code null} if it cannot tell. */
    public static String detect(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        int latin = 0, han = 0, kana = 0, devanagari = 0, hangul = 0, other = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) {
                continue;
            }
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            switch (script) {
                case LATIN: latin++; break;
                case HAN: han++; break;
                case HIRAGANA:
                case KATAKANA: kana++; break;
                case DEVANAGARI: devanagari++; break;
                case HANGUL: hangul++; break;
                default: other++; break;
            }
        }
        int cjk = han + kana;
        // Weight CJK characters: one ideograph carries about as much as a short Latin word.
        if (cjk * 3 >= latin && cjk >= 2) {
            return kana * 10 >= cjk || (kana > 0 && han == 0) ? JA : ZH;
        }
        if (devanagari * 2 >= latin && devanagari >= 3) {
            return HI;
        }
        if (latin < 8 || latin < hangul + other) {
            return null;
        }
        return detectLatin(text);
    }

    private static String detectLatin(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        Map<String, Double> score = new HashMap<>();
        for (String lang : LATIN) {
            score.put(lang, 0.0);
        }
        int words = 0;
        for (String raw : lower.split("[^\\p{L}']+")) {
            String w = raw.replaceAll("^'+|'+$", "");
            if (w.isEmpty()) {
                continue;
            }
            words++;
            int hits = 0;
            for (String lang : LATIN) {
                if (WORDS.get(lang).contains(w)) {
                    hits++;
                }
            }
            if (hits == 0) {
                continue;
            }
            // Words shared by several languages ("de", "la", "que") count for less.
            double weight = 1.0 / hits;
            for (String lang : LATIN) {
                if (WORDS.get(lang).contains(w)) {
                    score.put(lang, score.get(lang) + weight);
                }
            }
        }
        for (int i = 0; i < lower.length(); i++) {
            switch (lower.charAt(i)) {
                case 'ã': case 'õ': add(score, PT, 1.5); break;
                case 'ç': add(score, PT, 0.6); add(score, FR, 0.6); break;
                case 'ñ': case '¿': case '¡': add(score, ES, 1.5); break;
                case 'è': add(score, FR, 0.5); add(score, IT, 0.5); break;
                case 'ù': case 'œ': case 'ë': case 'ï': case 'î': case 'û': add(score, FR, 1.0); break;
                case 'ê': add(score, FR, 0.6); add(score, PT, 0.6); break;
                case 'â': add(score, PT, 0.5); add(score, FR, 0.5); break;
                case 'ò': case 'ì': add(score, IT, 1.0); break;
                case 'á': case 'í': case 'ó': case 'ú': add(score, ES, 0.3); add(score, PT, 0.3); break;
                default: break;
            }
        }
        String best = null;
        double bestScore = 0, second = 0;
        for (String lang : LATIN) {
            double s = score.get(lang);
            if (s > bestScore) {
                second = bestScore;
                bestScore = s;
                best = lang;
            } else if (s > second) {
                second = s;
            }
        }
        if (best == null || bestScore < 1.5 || bestScore < second * 1.25 + 0.5) {
            // Not enough evidence; long text with no function words is most likely code/English.
            return words >= 6 && bestScore == 0 ? EN : null;
        }
        return best;
    }

    private static void add(Map<String, Double> score, String lang, double v) {
        score.put(lang, score.get(lang) + v);
    }

    /**
     * Keeps a running guess for a whole message: each chunk uses its own language when that is
     * clear, otherwise the language of the message so far, otherwise {@code fallback}.
     */
    public static final class Tracker {
        private final String mFallback;
        private final StringBuilder mSoFar = new StringBuilder();
        private String mMessageLanguage;

        public Tracker(String fallback) {
            mFallback = fallback;
        }

        public String next(String chunk) {
            mSoFar.append(chunk).append(' ');
            String own = detect(chunk);
            String message = detect(mSoFar.length() > 4000 ? mSoFar.substring(mSoFar.length() - 4000) : mSoFar.toString());
            if (message != null) {
                mMessageLanguage = message;
            }
            if (own != null) {
                return own;
            }
            return mMessageLanguage != null ? mMessageLanguage : mFallback;
        }
    }
}
