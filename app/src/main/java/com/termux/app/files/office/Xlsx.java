package com.termux.app.files.office;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A workbook as HTML: one grid per sheet (with tabs), column letters and row numbers. */
final class Xlsx {

    private static final int MAX_ROWS = 1000;
    private static final int MAX_COLS = 60;

    private final Ooxml mPkg;
    private final List<String> mStrings = new ArrayList<>();
    /** Cell style index to number format: 0 general, 1 date, 2 time, 3 date-time, 4 percent. */
    private final List<Integer> mFormats = new ArrayList<>();
    private final List<Boolean> mBold = new ArrayList<>();
    private boolean mDate1904;

    private Xlsx(Ooxml pkg) {
        mPkg = pkg;
    }

    static String render(Ooxml pkg) throws IOException {
        Xlsx x = new Xlsx(pkg);
        String book = pkg.relOfType("", "/officeDocument");
        if (book == null) {
            book = "xl/workbook.xml";
        }
        Document wb = pkg.xml(book);
        if (wb == null) {
            throw new IOException("not an Excel workbook");
        }
        String date1904 = Ooxml.attr(Ooxml.child(wb.getDocumentElement(), "workbookPr"), "date1904");
        x.mDate1904 = date1904.equals("1") || date1904.equals("true");
        x.readStrings(pkg.relOfType(book, "/sharedStrings"));
        x.readStyles(pkg.relOfType(book, "/styles"));

        StringBuilder tabs = new StringBuilder("<div class=tabs>");
        StringBuilder sheets = new StringBuilder();
        int i = 0;
        for (Element s : Ooxml.all(wb.getDocumentElement(), "sheet")) {
            if (Ooxml.attr(s, "state").equals("veryHidden")) {
                continue;
            }
            String name = Ooxml.attr(s, "name");
            String path = pkg.rels(book).get(Ooxml.relId(s));
            tabs.append("<button onclick=\"show(").append(i).append(")\"").append(i == 0 ? " class=on" : "")
                    .append('>').append(Ooxml.esc(name)).append("</button>");
            sheets.append("<div class=sheet").append(i == 0 ? "" : " hidden").append('>');
            Document sheet = path == null ? null : pkg.xml(path);
            if (sheet == null) {
                sheets.append("<p class=note>This sheet has no cells (a chart or macro sheet).</p>");
            } else {
                x.sheet(sheet.getDocumentElement(), sheets);
            }
            sheets.append("</div>");
            i++;
        }
        tabs.append("</div>");
        String script = "<script>function show(n){var s=document.querySelectorAll('.sheet'),b=document.querySelectorAll('.tabs button');"
                + "for(var i=0;i<s.length;i++){s[i].hidden=i!=n;b[i].className=i==n?'on':'';}}</script>";
        return OfficeHtml.page("xlsx", (i > 1 ? tabs.toString() : "") + sheets + script);
    }

    private void readStrings(String path) throws IOException {
        Document d = path == null ? null : mPkg.xml(path);
        if (d == null) {
            return;
        }
        for (Element si : Ooxml.children(d.getDocumentElement(), "si")) {
            mStrings.add(richText(si));
        }
    }

    /** The text of a string item: its t, or the t of each run (phonetic hints left out). */
    private static String richText(Element si) {
        StringBuilder sb = new StringBuilder();
        for (Element e : Ooxml.children(si, null)) {
            if (e.getLocalName().equals("t")) {
                sb.append(e.getTextContent());
            } else if (e.getLocalName().equals("r")) {
                Element t = Ooxml.child(e, "t");
                if (t != null) sb.append(t.getTextContent());
            }
        }
        return sb.toString();
    }

    private void readStyles(String path) throws IOException {
        Document d = path == null ? null : mPkg.xml(path);
        if (d == null) {
            return;
        }
        Map<String, String> custom = new HashMap<>();
        for (Element f : Ooxml.all(d.getDocumentElement(), "numFmt")) {
            custom.put(Ooxml.attr(f, "numFmtId"), Ooxml.attr(f, "formatCode"));
        }
        List<Boolean> boldFonts = new ArrayList<>();
        Element fonts = Ooxml.child(d.getDocumentElement(), "fonts");
        for (Element font : Ooxml.children(fonts, "font")) {
            boldFonts.add(Ooxml.on(Ooxml.child(font, "b")));
        }
        Element xfs = Ooxml.child(d.getDocumentElement(), "cellXfs");
        for (Element xf : Ooxml.children(xfs, "xf")) {
            String id = Ooxml.attr(xf, "numFmtId");
            mFormats.add(kind(id, custom.get(id)));
            int font = (int) Ooxml.longAttr(xf, "fontId", 0);
            mBold.add(font < boldFonts.size() && boldFonts.get(font));
        }
    }

    static int kind(String id, String code) {
        int n;
        try {
            n = Integer.parseInt(id);
        } catch (NumberFormatException e) {
            n = -1;
        }
        if (n >= 14 && n <= 17 || n == 22) return n == 22 ? 3 : 1;
        if (n >= 18 && n <= 21 || n >= 45 && n <= 47) return 2;
        if (n == 9 || n == 10) return 4;
        if (code == null) return 0;
        // Drop quoted text, escapes and [colors]/[conditions] before looking for date letters.
        String c = code.replaceAll("\"[^\"]*\"|\\\\.|\\[[^\\]]*\\]", "").toLowerCase(Locale.ROOT);
        if (c.contains("%")) return 4;
        boolean date = c.matches(".*[dy].*") || c.matches(".*m.*") && !c.matches(".*[hs].*");
        boolean time = c.matches(".*[hs].*");
        return date && time ? 3 : date ? 1 : time ? 2 : 0;
    }

    private void sheet(Element ws, StringBuilder out) {
        Map<Long, String[]> cells = new HashMap<>();
        int maxRow = 0, maxCol = 0;
        boolean cut = false;
        Element data = Ooxml.child(ws, "sheetData");
        int rowIndex = 0;
        for (Element row : Ooxml.children(data, "row")) {
            int r = (int) Ooxml.longAttr(row, "r", rowIndex + 1);
            rowIndex = r;
            if (r > MAX_ROWS) {
                cut = true;
                break;
            }
            int colIndex = 0;
            for (Element c : Ooxml.children(row, "c")) {
                int col = colIndex + 1;
                String ref = Ooxml.attr(c, "r");
                if (!ref.isEmpty()) {
                    int[] rc = parseRef(ref);
                    if (rc != null) col = rc[1];
                }
                colIndex = col;
                if (col > MAX_COLS) {
                    cut = true;
                    continue;
                }
                String[] v = value(c);
                if (v == null) {
                    continue;
                }
                cells.put(key(r, col), v);
                maxRow = Math.max(maxRow, r);
                maxCol = Math.max(maxCol, col);
            }
        }
        // Merged cells: the top-left one spans, the others are left out.
        Map<Long, int[]> spans = new HashMap<>();
        Set<Long> covered = new HashSet<>();
        for (Element m : Ooxml.all(ws, "mergeCell")) {
            String[] parts = Ooxml.attr(m, "ref").split(":");
            if (parts.length != 2) continue;
            int[] a = parseRef(parts[0]), b = parseRef(parts[1]);
            if (a == null || b == null || a[0] > MAX_ROWS || a[1] > MAX_COLS) continue;
            spans.put(key(a[0], a[1]), new int[]{b[0] - a[0] + 1, b[1] - a[1] + 1});
            for (int r = a[0]; r <= Math.min(b[0], MAX_ROWS); r++) {
                for (int c = a[1]; c <= Math.min(b[1], MAX_COLS); c++) {
                    if (r != a[0] || c != a[1]) covered.add(key(r, c));
                }
            }
            maxRow = Math.max(maxRow, Math.min(b[0], MAX_ROWS));
            maxCol = Math.max(maxCol, Math.min(b[1], MAX_COLS));
        }
        if (maxRow == 0) {
            out.append("<p class=note>This sheet is empty.</p>");
            return;
        }
        out.append("<div class=grid><table><thead><tr><th></th>");
        for (int c = 1; c <= maxCol; c++) {
            out.append("<th>").append(column(c)).append("</th>");
        }
        out.append("</tr></thead><tbody>");
        for (int r = 1; r <= maxRow; r++) {
            out.append("<tr><th>").append(r).append("</th>");
            for (int c = 1; c <= maxCol; c++) {
                long k = key(r, c);
                if (covered.contains(k)) continue;
                String[] v = cells.get(k);
                int[] span = spans.get(k);
                out.append("<td");
                if (span != null) {
                    if (span[0] > 1) out.append(" rowspan=").append(span[0]);
                    if (span[1] > 1) out.append(" colspan=").append(span[1]);
                }
                if (v != null) {
                    String cls = (v[1].equals("n") ? "num" : "") + (v[2].equals("b") ? " b" : "");
                    if (!cls.trim().isEmpty()) out.append(" class=\"").append(cls.trim()).append('"');
                    out.append('>').append(Ooxml.esc(v[0]));
                } else {
                    out.append('>');
                }
                out.append("</td>");
            }
            out.append("</tr>");
        }
        out.append("</tbody></table></div>");
        if (cut) {
            out.append("<p class=note>Only the first ").append(MAX_ROWS).append(" rows and ").append(MAX_COLS)
                    .append(" columns are shown.</p>");
        }
    }

    /** {text, "n" for numbers else "s", "b" when bold} of a cell, or null when it is empty. */
    private String[] value(Element c) {
        String t = Ooxml.attr(c, "t");
        int style = (int) Ooxml.longAttr(c, "s", 0);
        String bold = style < mBold.size() && mBold.get(style) ? "b" : "";
        Element v = Ooxml.child(c, "v");
        String raw = v == null ? null : v.getTextContent();
        switch (t) {
            case "s":
                try {
                    int i = Integer.parseInt(raw == null ? "" : raw.trim());
                    return new String[]{i < mStrings.size() ? mStrings.get(i) : "", "s", bold};
                } catch (NumberFormatException e) {
                    return null;
                }
            case "inlineStr":
                return new String[]{richText(Ooxml.child(c, "is")), "s", bold};
            case "b":
                return raw == null ? null : new String[]{"1".equals(raw.trim()) ? "TRUE" : "FALSE", "s", bold};
            case "e":
            case "str":
                return raw == null ? null : new String[]{raw, "s", bold};
            default:
                if (raw == null || raw.isEmpty()) {
                    return null;
                }
                int kind = style < mFormats.size() ? mFormats.get(style) : 0;
                return new String[]{number(raw, kind, mDate1904), "n", bold};
        }
    }

    static String number(String raw, int kind, boolean date1904) {
        double d;
        try {
            d = Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return raw;
        }
        switch (kind) {
            case 1:
            case 2:
            case 3:
                return date(d, kind, date1904);
            case 4:
                return plain(d * 100) + "%";
            default:
                return plain(d);
        }
    }

    /** At most 10 significant digits, without float noise (0.1+0.2) or exponents. */
    static String plain(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return String.valueOf(d);
        }
        BigDecimal b = new BigDecimal(d).round(new MathContext(10)).stripTrailingZeros();
        String s = b.toPlainString();
        return s.equals("-0") ? "0" : s;
    }

    /** An Excel serial date (days since 1899-12-30, or 1904-01-01) as ISO text. */
    static String date(double serial, int kind, boolean date1904) {
        long days = (long) Math.floor(serial);
        long seconds = Math.round((serial - days) * 86400);
        if (seconds >= 86400) {
            days++;
            seconds -= 86400;
        }
        // Days from 1970-01-01.
        long epochDay = days + (date1904 ? -24107 : -25569);
        long[] ymd = civil(epochDay);
        String date = String.format(Locale.ROOT, "%04d-%02d-%02d", ymd[0], ymd[1], ymd[2]);
        String time = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        if (time.endsWith(":00")) time = time.substring(0, 5);
        return kind == 1 ? date : kind == 2 ? time : date + " " + time;
    }

    /** Year, month, day of a day count from 1970-01-01 (Howard Hinnant's algorithm). */
    private static long[] civil(long z) {
        z += 719468;
        long era = (z >= 0 ? z : z - 146096) / 146097;
        long doe = z - era * 146097;
        long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
        long y = yoe + era * 400;
        long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        long mp = (5 * doy + 2) / 153;
        long d = doy - (153 * mp + 2) / 5 + 1;
        long m = mp < 10 ? mp + 3 : mp - 9;
        return new long[]{m <= 2 ? y + 1 : y, m, d};
    }

    /** "B12" to {12, 2}. */
    static int[] parseRef(String ref) {
        int i = 0, col = 0;
        while (i < ref.length() && Character.isLetter(ref.charAt(i))) {
            col = col * 26 + (Character.toUpperCase(ref.charAt(i)) - 'A' + 1);
            i++;
        }
        if (i == 0 || i == ref.length()) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(ref.substring(i).replace("$", "")), col};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String column(int c) {
        StringBuilder sb = new StringBuilder();
        while (c > 0) {
            c--;
            sb.insert(0, (char) ('A' + c % 26));
            c /= 26;
        }
        return sb.toString();
    }

    private static long key(int r, int c) {
        return (long) r << 20 | c;
    }
}
