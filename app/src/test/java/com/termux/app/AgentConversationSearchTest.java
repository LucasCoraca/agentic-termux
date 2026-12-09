package com.termux.app;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class AgentConversationSearchTest {

    private static AgentConversations.Conversation conversation(String title, String... messages) {
        AgentConversations.Conversation c = new AgentConversations.Conversation(title);
        c.title = title;
        for (int i = 0; i < messages.length; i++) {
            AgentConversations.Item item = new AgentConversations.Item();
            item.type = i % 2 == 0 ? "user" : "assistant";
            item.content = messages[i];
            c.items.add(item);
        }
        return c;
    }

    private final List<AgentConversations.Conversation> all = Arrays.asList(
            conversation("Python setup", "How do I install python?", "Run pkg install python."),
            conversation("Weather", "Is it going to rain in São Paulo?", "Light rain this evening."),
            conversation("Café notes", "List three coffee drinks", "Espresso, latte and cortado."));

    @Test
    public void emptyQueryShowsEverythingInOrder() {
        List<AgentConversationSearch.Result> r = AgentConversationSearch.search(all, "  ");
        Assert.assertEquals(3, r.size());
        Assert.assertEquals("Python setup", r.get(0).conversation.title);
        Assert.assertNull(r.get(0).snippet);
    }

    @Test
    public void matchesTitleWithoutSnippet() {
        List<AgentConversationSearch.Result> r = AgentConversationSearch.search(all, "WEATHER");
        Assert.assertEquals(1, r.size());
        Assert.assertNull(r.get(0).snippet);
    }

    @Test
    public void matchesMessagesIgnoringAccentsAndHighlightsTheWord() {
        List<AgentConversationSearch.Result> r = AgentConversationSearch.search(all, "sao paulo");
        Assert.assertEquals(1, r.size());
        AgentConversationSearch.Result hit = r.get(0);
        Assert.assertEquals("São", hit.snippet.substring(hit.matchStart, hit.matchEnd));
        // "cafe" is in the title (accent folded), "latte" only in a message.
        List<AgentConversationSearch.Result> cafe = AgentConversationSearch.search(all, "cafe latte");
        Assert.assertEquals(1, cafe.size());
        Assert.assertEquals("latte", cafe.get(0).snippet.substring(cafe.get(0).matchStart, cafe.get(0).matchEnd));
    }

    @Test
    public void everyWordMustMatchSomewhere() {
        Assert.assertEquals(1, AgentConversationSearch.search(all, "python pkg").size());
        Assert.assertEquals(0, AgentConversationSearch.search(all, "python rain").size());
    }

    @Test
    public void longMessagesAreCutAroundTheMatch() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            text.append("filler words here\n");
        }
        text.append("the needle is here");
        List<AgentConversationSearch.Result> r = AgentConversationSearch.search(
                Arrays.asList(conversation("Long", text.toString())), "needle");
        AgentConversationSearch.Result hit = r.get(0);
        Assert.assertTrue(hit.snippet.startsWith("…"));
        Assert.assertFalse(hit.snippet.contains("\n"));
        Assert.assertEquals("needle", hit.snippet.substring(hit.matchStart, hit.matchEnd));
    }
}
