package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LoopDetectorTest {

    private static final String A = LoopDetector.key("read_file", "{\"path\":\"a.txt\"}");
    private static final String B = LoopDetector.key("shell", "{\"command\":\"ls\"}");
    private static final String C = LoopDetector.key("edit_file", "{\"path\":\"a.txt\"}");

    @Test
    void keyIgnoresArgumentOrderAndWhitespace() {
        assertEquals(LoopDetector.key("t", "{\"a\":1,\"b\":{\"y\":2,\"x\":[1,2]}}"),
                LoopDetector.key("t", "{ \"b\": {\"x\": [1, 2], \"y\": 2}, \"a\": 1 }"));
        assertTrue(!LoopDetector.key("t", "{\"x\":[1,2]}").equals(LoopDetector.key("t", "{\"x\":[2,1]}")));
    }

    @Test
    void sameCallSameResultWarnsOnThirdThenBlocks() {
        LoopDetector d = new LoopDetector(3);
        assertNull(d.record(A, "read_file", "missing"));
        assertNull(d.record(A, "read_file", "missing"));
        String warning = d.record(A, "read_file", "missing");
        assertNotNull(warning);
        assertTrue(warning.contains("`read_file`") && warning.contains("3 times"));
        assertEquals(LoopDetector.Verdict.BLOCK, d.check(A));
        assertEquals(LoopDetector.Verdict.OK, d.check(B)); // A different call is a way out.
        assertEquals(LoopDetector.Verdict.BLOCK, d.check(A));
        assertEquals(LoopDetector.Verdict.STOP, d.check(A));
    }

    @Test
    void changingResultsAreNotALoop() {
        LoopDetector d = new LoopDetector(3);
        for (int i = 0; i < 10; i++) {
            assertEquals(LoopDetector.Verdict.OK, d.check(B));
            assertNull(d.record(B, "shell", "progress " + i));
        }
    }

    @Test
    void detectsAlternatingCycle() {
        LoopDetector d = new LoopDetector(3);
        String warning = null;
        for (int i = 0; i < 3; i++) {
            assertNull(warning);
            assertNull(d.record(A, "read_file", "old"));
            warning = d.record(B, "shell", "a.txt");
        }
        assertNotNull(warning);
        assertTrue(warning.contains("cycle of 2 calls"));
        assertEquals(LoopDetector.Verdict.BLOCK, d.check(A)); // A is what the cycle does next.
        assertEquals(LoopDetector.Verdict.OK, d.check(B));
    }

    @Test
    void occasionalRepeatsDuringRealWorkAreNotALoop() {
        LoopDetector d = new LoopDetector(3);
        for (int i = 0; i < 4; i++) {
            assertNull(d.record(B, "shell", "same listing"));
            assertNull(d.record(LoopDetector.key("edit_file", "{\"n\":" + i + "}"), "edit_file", "ok"));
        }
    }

    @Test
    void progressAfterABlockResetsTheStopCount() {
        LoopDetector d = new LoopDetector(3);
        for (int i = 0; i < 3; i++) {
            d.record(A, "read_file", "missing");
        }
        assertEquals(LoopDetector.Verdict.BLOCK, d.check(A));
        assertEquals(LoopDetector.Verdict.BLOCK, d.check(A));
        assertNull(d.record(C, "edit_file", "created a.txt"));
        assertEquals(LoopDetector.Verdict.OK, d.check(A)); // State changed: run it again.
        assertNull(d.record(A, "read_file", "hello"));
    }
}
