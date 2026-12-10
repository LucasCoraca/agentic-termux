package com.termux.agent.core.tool;

import java.io.File;
import java.io.IOException;

/** Draws a PDF's pages as images (the app uses Android's PDF renderer). */
public interface PdfPages {

    int count(File pdf) throws IOException;

    /** Page {@code page} (from 1) as a data: URL. */
    String render(File pdf, int page) throws IOException;
}
