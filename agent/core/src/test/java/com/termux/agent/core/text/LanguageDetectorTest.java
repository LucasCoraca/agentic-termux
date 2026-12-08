package com.termux.agent.core.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class LanguageDetectorTest {

    @Test
    void detectsLatinLanguages() {
        assertEquals("en", LanguageDetector.detect("I created the file and ran the tests, all of them pass now."));
        assertEquals("pt", LanguageDetector.detect("Eu criei o arquivo e rodei os testes, todos estão passando agora."));
        assertEquals("pt", LanguageDetector.detect("Não consegui encontrar o arquivo. Você quer que eu crie um novo?"));
        assertEquals("es", LanguageDetector.detect("He creado el archivo y los tests pasan. ¿Quieres que haga algo más?"));
        assertEquals("fr", LanguageDetector.detect("J'ai créé le fichier et les tests passent. Voulez-vous que je fasse autre chose ?"));
        assertEquals("it", LanguageDetector.detect("Ho creato il file e i test sono tutti verdi. Vuoi che faccia anche questo?"));
    }

    @Test
    void detectsScripts() {
        assertEquals("zh", LanguageDetector.detect("我已经创建了这个文件，所有测试都通过了。"));
        assertEquals("ja", LanguageDetector.detect("ファイルを作成しました。すべてのテストが通りました。"));
        assertEquals("hi", LanguageDetector.detect("मैंने फ़ाइल बना दी है और सभी परीक्षण पास हो गए हैं।"));
    }

    @Test
    void shortOrAmbiguousTextIsUnknown() {
        assertNull(LanguageDetector.detect("OK"));
        assertNull(LanguageDetector.detect("ls -la"));
        assertNull(LanguageDetector.detect(""));
    }

    @Test
    void trackerFallsBackToMessageLanguage() {
        LanguageDetector.Tracker tracker = new LanguageDetector.Tracker("en");
        assertEquals("pt", tracker.next("Pronto, já atualizei o arquivo de configuração para você."));
        assertEquals("pt", tracker.next("Feito."));
        LanguageDetector.Tracker fresh = new LanguageDetector.Tracker("en");
        assertEquals("en", fresh.next("Done."));
    }
}
