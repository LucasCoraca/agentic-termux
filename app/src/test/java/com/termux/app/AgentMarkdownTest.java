package com.termux.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class AgentMarkdownTest {

    @Test
    public void tableRightAfterTextGetsABlankLine() {
        assertEquals("**Public (19)**\n\n| Repo | Updated |\n|---|---|\n| a | b |\n\n\u00A0",
                AgentMarkdown.separateTables("**Public (19)**\n| Repo | Updated |\n|---|---|\n| a | b |"));
    }

    @Test
    public void textRightAfterTableIsNotARow() {
        assertEquals("| A | B |\n| :-- | --: |\n| 1 | 2 |\n\nThat's all.",
                AgentMarkdown.separateTables("| A | B |\n| :-- | --: |\n| 1 | 2 |\nThat's all."));
    }

    @Test
    public void leavesEverythingElseAlone() {
        String ok = "Intro\n\n| A | B |\n|---|---|\n| 1 | 2 |\n\nEnd";
        assertEquals("| A |\n|---|\n| 1 |\n\n\u00A0", AgentMarkdown.separateTables("| A |\n|---|\n| 1 |\n"));
        assertEquals(ok, AgentMarkdown.separateTables(ok));
        String setext = "Title | subtitle\n---\ntext";
        assertEquals(setext, AgentMarkdown.separateTables(setext));
        String code = "```\nx\n| A | B |\n|---|---|\n```";
        assertEquals(code, AgentMarkdown.separateTables(code));
        assertEquals("a | b", AgentMarkdown.separateTables("a | b"));
    }
}
