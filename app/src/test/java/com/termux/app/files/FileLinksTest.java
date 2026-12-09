package com.termux.app.files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FileLinksTest {

    private static final String WORK = "/home/me/project";
    private static final String HOME = "/home/me";

    private static FileLinks.Target parse(String link) {
        return FileLinks.parse(link, WORK, HOME);
    }

    @Test
    public void relativePathsResolveAgainstTheWorkingDirectory() {
        assertEquals("/home/me/project/src/main.py", parse("src/main.py").file.getPath());
        assertEquals("/home/me/project/src/main.py", parse("./src/main.py").file.getPath());
        assertEquals("/home/me/other/a.txt", parse("../other/a.txt").file.getPath());
        assertEquals(0, parse("src/main.py").line);
    }

    @Test
    public void absoluteHomeAndFileUrls() {
        assertEquals("/etc/hosts", parse("/etc/hosts").file.getPath());
        assertEquals("/home/me/notes.md", parse("~/notes.md").file.getPath());
        assertEquals("/home/me", parse("~").file.getPath());
        assertEquals("/tmp/a b.txt", parse("file:///tmp/a%20b.txt").file.getPath());
    }

    @Test
    public void lineNumbers() {
        assertEquals(42, parse("src/main.py:42").line);
        assertEquals("/home/me/project/src/main.py", parse("src/main.py:42").file.getPath());
        assertEquals(42, parse("src/main.py:42:7").line);
        assertEquals(12, parse("README.md#L12").line);
        assertEquals(12, parse("README.md#L12-L20").line);
        assertEquals(3, parse("app.py:3").line);
    }

    @Test
    public void webAndAppLinksAreNotFiles() {
        assertNull(parse("https://example.com/a.py"));
        assertNull(parse("mailto:a@b.c"));
        assertNull(parse("tel:123"));
        assertNull(parse(""));
    }

    @Test
    public void inlineCodeThatLooksLikeAPath() {
        assertTrue(FileLinks.looksLikePath("src/main.py"));
        assertTrue(FileLinks.looksLikePath("README.md"));
        assertTrue(FileLinks.looksLikePath("main.py:42"));
        assertTrue(FileLinks.looksLikePath("~/notes"));
        assertTrue(FileLinks.looksLikePath("app/build/"));
        assertFalse(FileLinks.looksLikePath("npm install"));
        assertFalse(FileLinks.looksLikePath("print(x)"));
        assertFalse(FileLinks.looksLikePath("--force"));
        assertFalse(FileLinks.looksLikePath("x = 1"));
        assertFalse(FileLinks.looksLikePath("true"));
        assertFalse(FileLinks.looksLikePath("https://a.b/c"));
    }

    @Test
    public void insideAndRelative() {
        java.io.File root = new java.io.File(WORK);
        assertTrue(FileLinks.isInside(new java.io.File(WORK + "/a/b"), root));
        assertFalse(FileLinks.isInside(new java.io.File(WORK + "-old/a"), root));
        assertEquals("a/b", FileLinks.relative(new java.io.File(WORK + "/a/b"), root));
        assertEquals("/etc/x", FileLinks.relative(new java.io.File("/etc/x"), root));
    }
}
