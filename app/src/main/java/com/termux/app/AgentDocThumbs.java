package com.termux.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;
import android.util.Base64;

import com.termux.agent.core.office.OfficeText;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** PDF pages for the model, and miniatures of documents for the chat. */
public final class AgentDocThumbs {

    private AgentDocThumbs() {
    }

    public static boolean supports(String path) {
        String ext = extension(path);
        return ext.equals("pdf") || OfficeText.supports(ext);
    }

    public static String extension(String path) {
        int dot = path.lastIndexOf('.');
        return dot < 0 ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    // ---- PDF ---------------------------------------------------------------------------------

    public static int pdfPageCount(File pdf) throws IOException {
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)) {
            PdfRenderer r = new PdfRenderer(fd);
            try {
                return r.getPageCount();
            } finally {
                r.close();
            }
        } catch (RuntimeException e) {
            throw new IOException("not a readable PDF", e);
        }
    }

    /** Page {@code index} (from 0) on white, its longest edge {@code maxEdge} pixels. */
    public static Bitmap pdfPage(File pdf, int index, int maxEdge) throws IOException {
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)) {
            PdfRenderer r = new PdfRenderer(fd);
            try {
                PdfRenderer.Page page = r.openPage(index);
                try {
                    float scale = maxEdge / (float) Math.max(1, Math.max(page.getWidth(), page.getHeight()));
                    Bitmap b = Bitmap.createBitmap(Math.max(1, Math.round(page.getWidth() * scale)),
                            Math.max(1, Math.round(page.getHeight() * scale)), Bitmap.Config.ARGB_8888);
                    b.eraseColor(Color.WHITE);
                    page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    return b;
                } finally {
                    page.close();
                }
            } finally {
                r.close();
            }
        } catch (RuntimeException e) {
            throw new IOException("can't draw page " + (index + 1), e);
        }
    }

    /** A page as a JPEG data: URL for the model (1600px: small print stays readable). */
    public static String pdfPageDataUrl(File pdf, int page) throws IOException {
        Bitmap b = pdfPage(pdf, page - 1, 1600);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 85, out);
        b.recycle();
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    // ---- miniatures --------------------------------------------------------------------------

    /**
     * A miniature of the document: a PDF's first page; for Word, Excel and PowerPoint the
     * thumbnail Office saved in the file, or else a little page with the start of its text.
     */
    public static Bitmap thumbnail(File file, int maxEdge) {
        String ext = extension(file.getName());
        try {
            if (ext.equals("pdf")) {
                return pdfPage(file, 0, maxEdge);
            }
            if (!OfficeText.supports(ext)) {
                return null;
            }
            Bitmap saved = savedThumbnail(file, maxEdge);
            return saved != null ? saved : textPage(file, ext, maxEdge);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    /** docProps/thumbnail.jpeg (or .png), which PowerPoint and some others save. */
    private static Bitmap savedThumbnail(File file, int maxEdge) {
        try (ZipFile zip = new ZipFile(file)) {
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (!name.startsWith("docprops/thumbnail.") || entry.getSize() > 4_000_000) {
                    continue;
                }
                if (!(name.endsWith(".jpeg") || name.endsWith(".jpg") || name.endsWith(".png"))) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    Bitmap b = BitmapFactory.decodeStream(in);
                    // Tiny placeholders (some apps save 1x1 or 32px icons) look worse than text.
                    if (b != null && Math.max(b.getWidth(), b.getHeight()) >= 96) {
                        return b;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    /** A white page with a colored band naming the type, and the document's first lines. */
    private static Bitmap textPage(File file, String ext, int maxEdge) throws IOException {
        String text = OfficeText.extract(file, ext);
        boolean portrait = ext.startsWith("doc");
        int w = portrait ? Math.round(maxEdge * 0.75f) : maxEdge;
        int h = portrait ? maxEdge : Math.round(maxEdge * 0.75f);
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.WHITE);
        int accent = ext.startsWith("xls") ? 0xFF1D6F42 : ext.startsWith("ppt") ? 0xFFC43E1C : 0xFF2B579A;
        Paint band = new Paint();
        band.setColor(accent);
        float bandH = h * 0.12f;
        c.drawRect(0, 0, w, bandH, band);
        Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        label.setColor(Color.WHITE);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setTextSize(bandH * 0.55f);
        c.drawText(ext.toUpperCase(Locale.ROOT), w * 0.06f, bandH * 0.72f, label);

        Paint body = new Paint(Paint.ANTI_ALIAS_FLAG);
        body.setColor(0xFF333333);
        float size = h / 16f;
        body.setTextSize(size);
        float x = w * 0.07f;
        float y = bandH + size * 1.5f;
        float maxWidth = w - 2 * x;
        if (ext.startsWith("xls") && drawGrid(c, text, body, bandH, w, h)) {
            return b;
        }
        boolean first = true;
        for (String raw : text.split("\n")) {
            String line = clean(raw);
            if (line.isEmpty() || line.matches("(Presentation|Workbook|Document) with .*|Cells [A-Z]+\\d+.*|Merged: .*|\\[image\\]")) {
                continue;
            }
            if (y > h - size * 0.4f) {
                break;
            }
            body.setTypeface(first ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            int n = body.breakText(line, true, maxWidth, null);
            c.drawText(line, 0, n, x, y, body);
            y += size * 1.35f;
            first = false;
        }
        return b;
    }

    /**
     * The first sheet's cells as a grid, like a spreadsheet: the extracted table without its
     * column letters and row numbers. False when there is no table.
     */
    private static boolean drawGrid(Canvas c, String text, Paint body, float top, int w, int h) {
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        boolean started = false;
        for (String raw : text.split("\n")) {
            String t = raw.trim();
            if (t.startsWith("|")) {
                started = true;
                if (!t.matches("\\|?\\s*:?-{3,}.*")) {
                    String[] cells = t.replaceAll("^\\|\\s*|\\s*\\|$", "").split("\\s*\\|\\s*", -1);
                    rows.add(cells);
                }
            } else if (started) {
                break; // Only the first sheet.
            }
        }
        if (rows.size() < 2) {
            return false;
        }
        rows.remove(0); // Column letters.
        int cols = 0;
        for (String[] r : rows) {
            cols = Math.max(cols, r.length - 1);
        }
        cols = Math.min(Math.max(cols, 1), 5);
        float rowH = h / 9f;
        float cellW = w / (float) cols;
        Paint line = new Paint();
        line.setColor(0xFFD6D6D6);
        line.setStrokeWidth(Math.max(1, h / 300f));
        Paint header = new Paint();
        header.setColor(0xFFF1F1F1);
        c.drawRect(0, top, w, top + rowH, header);
        body.setTextSize(rowH * 0.48f);
        float y = top;
        for (int i = 0; i < rows.size() && y < h; i++) {
            String[] r = rows.get(i);
            body.setTypeface(i == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            for (int col = 0; col < cols; col++) {
                String cell = col + 1 < r.length ? r[col + 1].replace("**", "") : "";
                float pad = cellW * 0.08f;
                int n = body.breakText(cell, true, cellW - 2 * pad, null);
                c.drawText(cell, 0, n, col * cellW + pad, y + rowH * 0.68f, body);
            }
            y += rowH;
            c.drawLine(0, y, w, y, line);
        }
        for (int col = 1; col < cols; col++) {
            c.drawLine(col * cellW, top, col * cellW, h, line);
        }
        return true;
    }

    /** Markdown and table syntax out of an extracted line. */
    private static String clean(String line) {
        String s = line.trim();
        if (s.matches("\\|?\\s*:?-{3,}.*")) {
            return ""; // A table's delimiter row.
        }
        s = s.replaceAll("^#+\\s*", "").replaceAll("^[-*]\\s+", "• ").replace("**", "").replace("`", "");
        if (s.startsWith("|")) {
            s = s.replaceAll("^\\|\\s*|\\s*\\|$", "").replaceAll("\\s*\\|\\s*", "   ");
        }
        return s.trim();
    }
}
