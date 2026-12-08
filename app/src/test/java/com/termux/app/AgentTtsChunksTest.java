package com.termux.app;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class AgentTtsChunksTest {

    @Test
    public void splitsSentencesAndShortensTheFirstOne() {
        List<String> chunks = AgentTts.speechChunks(
                "The sky bruised purple and grey, a slow spreading infection of storm clouds that swallowed the sun. "
                        + "The air grew heavy. Birds fell silent. Then the first drops fell.", true);
        Assert.assertEquals(Arrays.asList(
                "The sky bruised purple and grey,",
                "a slow spreading infection of storm clouds that swallowed the sun.",
                "The air grew heavy. Birds fell silent.",
                "Then the first drops fell."), chunks);
    }

    @Test
    public void keepsTheFirstSentenceWholeWhenAlreadySpeaking() {
        String sentence = "The sky bruised purple and grey, a slow spreading infection of storm clouds that swallowed the sun.";
        Assert.assertEquals(Collections.singletonList(sentence), AgentTts.speechChunks(sentence, false));
    }

    @Test
    public void doesNotSplitAbbreviationsOrDecimals() {
        Assert.assertEquals(Arrays.asList("Ok. Use e.g. pkg install python.", "Version 3.12 is fine! Done?"),
                AgentTts.speechChunks("Ok. Use e.g. pkg install python. Version 3.12 is fine! Done?", true));
    }

    @Test
    public void joinsShortSentencesAndHandlesSingleSentences() {
        Assert.assertEquals(Collections.singletonList("Short one."), AgentTts.speechChunks("Short one.", true));
        Assert.assertEquals(Collections.singletonList("Yes. No. Maybe so."), AgentTts.speechChunks("Yes. No. Maybe so.", true));
    }
}
