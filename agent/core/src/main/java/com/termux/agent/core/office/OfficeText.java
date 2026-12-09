package com.termux.agent.core.office;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipException;

/**
 * The text of Word, Excel and PowerPoint files as Markdown, for the agent to read: headings,
 * lists and tables of documents; every sheet as a table with its cell references and formulas;
 * the text, tables, pictures' descriptions and speaker notes of every slide.
 */
public final class OfficeText {

    private static final Set<String> WORD = new HashSet<>(Arrays.asList("docx", "docm", "dotx", "dotm"));
    private static final Set<String> EXCEL = new HashSet<>(Arrays.asList("xlsx", "xlsm", "xltx", "xltm"));
    private static final Set<String> POWERPOINT = new HashSet<>(Arrays.asList("pptx", "pptm", "ppsx", "ppsm", "potx", "potm"));
    private static final Set<String> OLD = new HashSet<>(Arrays.asList("doc", "xls", "ppt", "pps", "dot", "xlt", "pot"));

    /** Rows of one sheet given to the agent. */
    private static final int MAX_ROWS = 2000;
    private static final int MAX_COLS = 100;

    private OfficeText() {
    }

    public static boolean supports(String extension) {
        String e = extension.toLowerCase(Locale.ROOT);
        return WORD.contains(e) || EXCEL.contains(e) || POWERPOINT.contains(e);
    }

    /** Old binary Office formats, which are not read. */
    public static boolean isOldFormat(String extension) {
        return OLD.contains(extension.toLowerCase(Locale.ROOT));
    }

    public static String extract(File file, String extension) throws IOException {
        String e = extension.toLowerCase(Locale.ROOT);
        try (Ooxml pkg = new Ooxml(file)) {
            if (WORD.contains(e)) return new Word(pkg).text();
            if (EXCEL.contains(e)) return new Excel(pkg).text();
            if (POWERPOINT.contains(e)) return new Slides(pkg).text();
            throw new IOException("unsupported file type: " + extension);
        } catch (ZipException ex) {
            throw new IOException("not an Office Open XML file (it may be an old binary .doc/.xls/.ppt renamed)", ex);
        }
    }

    /** A Markdown table cell: one line, pipes escaped. */
    static String cell(String s) {
        return s.replace("\\", "\\\\").replace("|", "\\|").replace("\r", "").replace("\n", "<br>").trim();
    }

    // ---- Word ------------------------------------------------------------------------------

    private static final class Word {
        private final Ooxml mPkg;
        private String mPart = "word/document.xml";
        private final Map<String, Integer> mHeadings = new HashMap<>();
        private final Map<String, String> mNumAbstract = new HashMap<>();
        private final Map<String, String> mNumFormats = new HashMap<>();
        private final Map<String, Integer> mCounters = new HashMap<>();
        private final StringBuilder mOut = new StringBuilder();

        Word(Ooxml pkg) {
            mPkg = pkg;
        }

        String text() throws IOException {
            String main = mPkg.relOfType("", "/officeDocument");
            if (main != null && mPkg.has(main)) mPart = main;
            Document doc = mPkg.xml(mPart);
            if (doc == null) throw new IOException("not a Word document");
            String stylesPath = mPkg.relOfType(mPart, "/styles");
            Document styles = stylesPath == null ? null : mPkg.xml(stylesPath);
            if (styles != null) {
                for (Element s : Ooxml.all(styles.getDocumentElement(), "style")) {
                    String name = Ooxml.attr(Ooxml.child(s, "name"), "val").toLowerCase(Locale.ROOT);
                    int level = name.equals("title") ? 1 : name.matches("heading \\d") ? Math.min(6, name.charAt(8) - '0' + 1) : 0;
                    if (level > 0) mHeadings.put(Ooxml.attr(s, "styleId"), level);
                }
            }
            String numPath = mPkg.relOfType(mPart, "/numbering");
            Document numbering = numPath == null ? null : mPkg.xml(numPath);
            if (numbering != null) {
                for (Element a : Ooxml.all(numbering.getDocumentElement(), "abstractNum")) {
                    for (Element lvl : Ooxml.children(a, "lvl")) {
                        mNumFormats.put(Ooxml.attr(a, "abstractNumId") + ":" + Ooxml.attr(lvl, "ilvl"),
                                Ooxml.attr(Ooxml.child(lvl, "numFmt"), "val"));
                    }
                }
                for (Element num : Ooxml.children(numbering.getDocumentElement(), "num")) {
                    mNumAbstract.put(Ooxml.attr(num, "numId"), Ooxml.attr(Ooxml.child(num, "abstractNumId"), "val"));
                }
            }
            body(Ooxml.child(doc.getDocumentElement(), "body"));
            return mOut.toString().replaceAll("\n{3,}", "\n\n").trim() + "\n";
        }

        private void body(Element parent) throws IOException {
            for (Element e : Ooxml.children(parent, null)) {
                switch (e.getLocalName()) {
                    case "p":
                        paragraph(e);
                        break;
                    case "tbl":
                        table(e);
                        break;
                    case "sdt":
                        body(Ooxml.child(e, "sdtContent"));
                        break;
                    default:
                        break;
                }
            }
        }

        private void paragraph(Element p) throws IOException {
            Element pPr = Ooxml.child(p, "pPr");
            String style = Ooxml.attr(Ooxml.child(pPr, "pStyle"), "val");
            Integer heading = mHeadings.get(style);
            if (heading == null && style.toLowerCase(Locale.ROOT).matches("heading\\d")) {
                heading = Math.min(6, style.charAt(7) - '0' + 1);
            }
            String text = inline(p).trim();
            if (text.isEmpty()) {
                mOut.append('\n');
                return;
            }
            Element numPr = Ooxml.child(pPr, "numPr");
            if (heading != null) {
                mOut.append('\n').append(repeat('#', heading)).append(' ').append(text).append("\n\n");
            } else if (numPr != null && !Ooxml.attr(Ooxml.child(numPr, "numId"), "val").equals("0")) {
                String numId = Ooxml.attr(Ooxml.child(numPr, "numId"), "val");
                int level = (int) Math.max(0, Ooxml.longAttr(Ooxml.child(numPr, "ilvl"), "val", 0));
                mOut.append(repeat(' ', level * 2)).append(marker(numId, level)).append(' ').append(text).append('\n');
            } else {
                mOut.append(text).append("\n\n");
            }
        }

        private String marker(String numId, int level) {
            String abs = mNumAbstract.get(numId);
            String fmt = abs == null ? null : mNumFormats.get(abs + ":" + level);
            for (int l = level + 1; l < 9; l++) mCounters.remove(numId + ":" + l);
            if (fmt == null || fmt.isEmpty() || fmt.equals("bullet") || fmt.equals("none")) return "-";
            Integer last = mCounters.get(numId + ":" + level);
            int n = (last == null ? 0 : last) + 1;
            mCounters.put(numId + ":" + level, n);
            return n + ".";
        }

        private String inline(Element parent) throws IOException {
            StringBuilder sb = new StringBuilder();
            for (Element e : Ooxml.children(parent, null)) {
                switch (e.getLocalName()) {
                    case "r":
                        for (Element k : Ooxml.children(e, null)) {
                            String n = k.getLocalName();
                            if (n.equals("t")) sb.append(k.getTextContent());
                            else if (n.equals("tab")) sb.append('\t');
                            else if (n.equals("br") || n.equals("cr")) sb.append('\n');
                            else if (n.equals("drawing") || n.equals("pict")) sb.append(imageText(k));
                        }
                        break;
                    case "hyperlink": {
                        String text = inline(e);
                        String url = Ooxml.safeUrl(mPkg.rels(mPart).get(Ooxml.relId(e)));
                        sb.append(url != null && !text.trim().isEmpty() ? "[" + text + "](" + url + ")" : text);
                        break;
                    }
                    case "ins":
                    case "smartTag":
                    case "fldSimple":
                    case "customXml":
                        sb.append(inline(e));
                        break;
                    case "sdt":
                        sb.append(inline(Ooxml.child(e, "sdtContent")));
                        break;
                    default:
                        break;
                }
            }
            return sb.toString();
        }

        private void table(Element tbl) throws IOException {
            List<List<String>> rows = new ArrayList<>();
            int width = 0;
            for (Element tr : Ooxml.children(tbl, "tr")) {
                List<String> row = new ArrayList<>();
                for (Element tc : Ooxml.all(tr, "tc")) {
                    if (tc.getParentNode() != tr && !"sdtContent".equals(tc.getParentNode().getLocalName())) continue;
                    StringBuilder text = new StringBuilder();
                    for (Element p : Ooxml.children(tc, "p")) {
                        String t = inline(p).trim();
                        if (!t.isEmpty()) text.append(text.length() > 0 ? "\n" : "").append(t);
                    }
                    for (Element nested : Ooxml.children(tc, "tbl")) {
                        text.append(text.length() > 0 ? "\n" : "").append("[nested table]");
                        if (nested == null) break;
                    }
                    row.add(cell(text.toString()));
                    long span = Ooxml.longAttr(Ooxml.path(tc, "tcPr", "gridSpan"), "val", 1);
                    for (int i = 1; i < span; i++) row.add("");
                }
                width = Math.max(width, row.size());
                rows.add(row);
            }
            if (rows.isEmpty() || width == 0) return;
            mOut.append('\n');
            for (int r = 0; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                mOut.append('|');
                for (int c = 0; c < width; c++) mOut.append(' ').append(c < row.size() ? row.get(c) : "").append(" |");
                mOut.append('\n');
                if (r == 0) {
                    mOut.append('|');
                    for (int c = 0; c < width; c++) mOut.append(" --- |");
                    mOut.append('\n');
                }
            }
            mOut.append('\n');
        }
    }

    /** "[image: description]" for a picture, using its alt text when it has one. */
    static String imageText(Element drawing) {
        for (Element pr : Ooxml.all(drawing, "docPr")) {
            String d = Ooxml.attr(pr, "descr");
            if (!d.isEmpty()) return "[image: " + d.replace('\n', ' ') + "]";
        }
        for (Element pr : Ooxml.all(drawing, "cNvPr")) {
            String d = Ooxml.attr(pr, "descr");
            if (!d.isEmpty()) return "[image: " + d.replace('\n', ' ') + "]";
        }
        return "[image]";
    }

    // ---- Excel -----------------------------------------------------------------------------

    private static final class Excel {
        private final Ooxml mPkg;
        private final List<String> mStrings = new ArrayList<>();
        private final List<Integer> mFormats = new ArrayList<>();
        private boolean mDate1904;

        Excel(Ooxml pkg) {
            mPkg = pkg;
        }

        String text() throws IOException {
            String book = mPkg.relOfType("", "/officeDocument");
            if (book == null) book = "xl/workbook.xml";
            Document wb = mPkg.xml(book);
            if (wb == null) throw new IOException("not an Excel workbook");
            String d1904 = Ooxml.attr(Ooxml.child(wb.getDocumentElement(), "workbookPr"), "date1904");
            mDate1904 = d1904.equals("1") || d1904.equals("true");
            String sst = mPkg.relOfType(book, "/sharedStrings");
            Document strings = sst == null ? null : mPkg.xml(sst);
            if (strings != null) {
                for (Element si : Ooxml.children(strings.getDocumentElement(), "si")) mStrings.add(rich(si));
            }
            String stylesPath = mPkg.relOfType(book, "/styles");
            Document styles = stylesPath == null ? null : mPkg.xml(stylesPath);
            if (styles != null) {
                Map<String, String> custom = new HashMap<>();
                for (Element f : Ooxml.all(styles.getDocumentElement(), "numFmt")) {
                    custom.put(Ooxml.attr(f, "numFmtId"), Ooxml.attr(f, "formatCode"));
                }
                for (Element xf : Ooxml.children(Ooxml.child(styles.getDocumentElement(), "cellXfs"), "xf")) {
                    String id = Ooxml.attr(xf, "numFmtId");
                    mFormats.add(SheetFormat.kind(id, custom.get(id)));
                }
            }
            StringBuilder out = new StringBuilder();
            List<Element> sheets = Ooxml.all(wb.getDocumentElement(), "sheet");
            out.append("Workbook with ").append(sheets.size()).append(sheets.size() == 1 ? " sheet" : " sheets").append(".\n");
            Map<String, String> names = new HashMap<>();
            for (Element dn : Ooxml.all(wb.getDocumentElement(), "definedName")) {
                if (!Ooxml.attr(dn, "name").startsWith("_xlnm")) names.put(Ooxml.attr(dn, "name"), dn.getTextContent());
            }
            if (!names.isEmpty()) {
                out.append("Named ranges: ");
                boolean first = true;
                for (Map.Entry<String, String> n : names.entrySet()) {
                    out.append(first ? "" : ", ").append(n.getKey()).append(" = ").append(n.getValue());
                    first = false;
                }
                out.append('\n');
            }
            for (Element s : sheets) {
                String state = Ooxml.attr(s, "state");
                out.append("\n## Sheet: ").append(Ooxml.attr(s, "name")).append(state.isEmpty() || state.equals("visible") ? "" : " (" + state + ")").append('\n');
                String path = mPkg.rels(book).get(Ooxml.relId(s));
                Document sheet = path == null ? null : mPkg.xml(path);
                if (sheet == null) {
                    out.append("(no cells: a chart or macro sheet)\n");
                } else {
                    sheet(sheet.getDocumentElement(), out);
                }
            }
            return out.toString();
        }

        private static String rich(Element si) {
            StringBuilder sb = new StringBuilder();
            for (Element e : Ooxml.children(si, null)) {
                if (e.getLocalName().equals("t")) sb.append(e.getTextContent());
                else if (e.getLocalName().equals("r") && Ooxml.child(e, "t") != null) sb.append(Ooxml.child(e, "t").getTextContent());
            }
            return sb.toString();
        }

        private void sheet(Element ws, StringBuilder out) {
            Map<Long, String> cells = new HashMap<>();
            List<String> formulas = new ArrayList<>();
            int minRow = Integer.MAX_VALUE, maxRow = 0, minCol = Integer.MAX_VALUE, maxCol = 0;
            boolean cut = false;
            int rowIndex = 0;
            for (Element row : Ooxml.children(Ooxml.child(ws, "sheetData"), "row")) {
                int r = (int) Ooxml.longAttr(row, "r", rowIndex + 1);
                rowIndex = r;
                if (r > MAX_ROWS) {
                    cut = true;
                    break;
                }
                int colIndex = 0;
                for (Element c : Ooxml.children(row, "c")) {
                    int col = colIndex + 1;
                    int[] rc = SheetFormat.parseRef(Ooxml.attr(c, "r"));
                    if (rc != null) col = rc[1];
                    colIndex = col;
                    if (col > MAX_COLS) {
                        cut = true;
                        continue;
                    }
                    Element f = Ooxml.child(c, "f");
                    if (f != null && !f.getTextContent().isEmpty()) {
                        formulas.add(SheetFormat.column(col) + r + " =" + f.getTextContent());
                    }
                    String v = value(c);
                    if (v == null || v.isEmpty()) continue;
                    cells.put((long) r << 20 | col, v);
                    minRow = Math.min(minRow, r);
                    maxRow = Math.max(maxRow, r);
                    minCol = Math.min(minCol, col);
                    maxCol = Math.max(maxCol, col);
                }
            }
            if (cells.isEmpty()) {
                out.append("(empty)\n");
                return;
            }
            out.append("Cells ").append(SheetFormat.column(minCol)).append(minRow).append(':')
                    .append(SheetFormat.column(maxCol)).append(maxRow).append(" (row numbers on the left, columns in the header).\n\n");
            out.append("| |");
            for (int c = minCol; c <= maxCol; c++) out.append(' ').append(SheetFormat.column(c)).append(" |");
            out.append("\n|---|");
            for (int c = minCol; c <= maxCol; c++) out.append("---|");
            out.append('\n');
            for (int r = minRow; r <= maxRow; r++) {
                boolean any = false;
                for (int c = minCol; c <= maxCol && !any; c++) any = cells.containsKey((long) r << 20 | c);
                if (!any) continue;
                out.append("| ").append(r).append(" |");
                for (int c = minCol; c <= maxCol; c++) {
                    String v = cells.get((long) r << 20 | c);
                    out.append(' ').append(v == null ? "" : cell(v)).append(" |");
                }
                out.append('\n');
            }
            List<String> merges = new ArrayList<>();
            for (Element m : Ooxml.all(ws, "mergeCell")) merges.add(Ooxml.attr(m, "ref"));
            if (!merges.isEmpty()) out.append("\nMerged: ").append(join(merges)).append('\n');
            if (!formulas.isEmpty()) {
                out.append("\nFormulas (the table shows their last computed values):\n");
                for (String f : formulas) out.append("- ").append(f).append('\n');
            }
            if (cut) out.append("\n(Only the first ").append(MAX_ROWS).append(" rows and ").append(MAX_COLS).append(" columns are included.)\n");
        }

        private String value(Element c) {
            String t = Ooxml.attr(c, "t");
            Element v = Ooxml.child(c, "v");
            String raw = v == null ? null : v.getTextContent();
            switch (t) {
                case "s":
                    try {
                        int i = Integer.parseInt(raw == null ? "" : raw.trim());
                        return i < mStrings.size() ? mStrings.get(i) : "";
                    } catch (NumberFormatException e) {
                        return null;
                    }
                case "inlineStr":
                    return rich(Ooxml.child(c, "is"));
                case "b":
                    return raw == null ? null : "1".equals(raw.trim()) ? "TRUE" : "FALSE";
                case "e":
                case "str":
                    return raw;
                default: {
                    if (raw == null || raw.isEmpty()) return null;
                    int style = (int) Ooxml.longAttr(c, "s", 0);
                    int kind = style < mFormats.size() ? mFormats.get(style) : 0;
                    return SheetFormat.number(raw, kind, mDate1904);
                }
            }
        }
    }

    // ---- PowerPoint ------------------------------------------------------------------------

    private static final class Slides {
        private final Ooxml mPkg;

        Slides(Ooxml pkg) {
            mPkg = pkg;
        }

        /** A piece of a slide and where it is, for reading order. */
        private static final class Piece {
            final long y;
            final long x;
            final int order;
            final String text;

            Piece(long y, long x, int order, String text) {
                this.y = y;
                this.x = x;
                this.order = order;
                this.text = text;
            }
        }

        /** Reading order: main text first, then top to bottom in bands, left to right. */
        private static final java.util.Comparator<Piece> ORDER = (a, b) -> a.order != b.order ? Integer.compare(a.order, b.order)
                : a.y / 300000 != b.y / 300000 ? Long.compare(a.y, b.y) : Long.compare(a.x, b.x);

        String text() throws IOException {
            String pres = mPkg.relOfType("", "/officeDocument");
            if (pres == null) pres = "ppt/presentation.xml";
            Document d = mPkg.xml(pres);
            if (d == null) throw new IOException("not a PowerPoint presentation");
            List<Element> ids = Ooxml.all(d.getDocumentElement(), "sldId");
            StringBuilder out = new StringBuilder("Presentation with ").append(ids.size()).append(ids.size() == 1 ? " slide" : " slides").append(".\n");
            int n = 0;
            for (Element id : ids) {
                String part = mPkg.rels(pres).get(Ooxml.relId(id));
                Document slide = part == null ? null : mPkg.xml(part);
                if (slide == null) continue;
                n++;
                boolean hidden = Ooxml.attr(slide.getDocumentElement(), "show").equals("0");
                List<Piece> pieces = new ArrayList<>();
                String title = shapes(Ooxml.path(slide.getDocumentElement(), "cSld", "spTree"), part, pieces);
                out.append("\n## Slide ").append(n).append(title.isEmpty() ? "" : ": " + title).append(hidden ? " (hidden)" : "").append('\n');
                Collections.sort(pieces, ORDER);
                for (Piece p : pieces) out.append(p.text).append('\n');
                String notesPart = mPkg.relOfType(part, "/notesSlide");
                Document notes = notesPart == null ? null : mPkg.xml(notesPart);
                if (notes != null) {
                    StringBuilder nt = new StringBuilder();
                    for (Element sp : Ooxml.all(notes.getDocumentElement(), "sp")) {
                        Element ph = Ooxml.path(sp, "nvSpPr", "nvPr", "ph");
                        if (ph == null || !Ooxml.attr(ph, "type").equals("body")) continue;
                        String t = paragraphs(Ooxml.child(sp, "txBody"), false).trim();
                        if (!t.isEmpty()) nt.append(t);
                    }
                    if (nt.length() > 0) out.append("\nSpeaker notes:\n").append(nt).append('\n');
                }
            }
            return out.toString();
        }

        /** Adds the slide's pieces; returns its title. */
        private String shapes(Element tree, String part, List<Piece> pieces) throws IOException {
            String title = "";
            for (Element e : Ooxml.children(tree, null)) {
                Element xfrm = null;
                switch (e.getLocalName()) {
                    case "sp": {
                        Element ph = Ooxml.path(e, "nvSpPr", "nvPr", "ph");
                        String type = ph == null ? "" : Ooxml.attr(ph, "type");
                        if (type.equals("sldNum") || type.equals("dt") || type.equals("ftr")) break;
                        boolean isTitle = type.equals("title") || type.equals("ctrTitle");
                        boolean bullets = ph != null && (type.isEmpty() || type.equals("body") || type.equals("obj"));
                        String t = paragraphs(Ooxml.child(e, "txBody"), bullets).trim();
                        if (t.isEmpty()) break;
                        if (isTitle && title.isEmpty()) {
                            title = t.replace('\n', ' ');
                            break;
                        }
                        // A placeholder placed by its layout (no position of its own) is the slide's main text.
                        xfrm = Ooxml.path(e, "spPr", "xfrm");
                        pieces.add(piece(xfrm, type.equals("subTitle") || ph != null && xfrm == null ? 0 : 1, t));
                        break;
                    }
                    case "pic": {
                        xfrm = Ooxml.path(e, "spPr", "xfrm");
                        pieces.add(piece(xfrm, 1, imageText(e)));
                        break;
                    }
                    case "graphicFrame": {
                        xfrm = Ooxml.child(e, "xfrm");
                        Element data = Ooxml.path(e, "graphic", "graphicData");
                        Element tbl = Ooxml.child(data, "tbl");
                        if (tbl != null) {
                            pieces.add(piece(xfrm, 1, table(tbl)));
                        } else {
                            String uri = Ooxml.attr(data, "uri");
                            pieces.add(piece(xfrm, 1, uri.contains("chart") ? chart(e, part)
                                    : uri.contains("diagram") ? "[diagram (SmartArt)]" : "[embedded object]"));
                        }
                        break;
                    }
                    case "grpSp": {
                        List<Piece> inner = new ArrayList<>();
                        String t = shapes(e, part, inner);
                        if (title.isEmpty()) title = t;
                        // Positions inside a group are in the group's own coordinates: place its
                        // pieces, in their own order, where the group sits on the slide.
                        Piece at = piece(Ooxml.path(e, "grpSpPr", "xfrm"), 1, "");
                        Collections.sort(inner, ORDER);
                        for (Piece p : inner) pieces.add(new Piece(at.y, at.x, Math.min(p.order, at.order), p.text));
                        break;
                    }
                    default:
                        break;
                }
            }
            return title;
        }

        private static Piece piece(Element xfrm, int order, String text) {
            Element off = Ooxml.child(xfrm, "off");
            return new Piece(Ooxml.longAttr(off, "y", Long.MAX_VALUE / 2), Ooxml.longAttr(off, "x", 0), order, text);
        }

        private static String paragraphs(Element txBody, boolean bulletsByDefault) {
            StringBuilder sb = new StringBuilder();
            if (txBody == null) return "";
            for (Element p : Ooxml.children(txBody, "p")) {
                StringBuilder line = new StringBuilder();
                for (Element r : Ooxml.children(p, null)) {
                    String n = r.getLocalName();
                    if (n.equals("br")) line.append('\n');
                    else if (n.equals("r") || n.equals("fld")) {
                        Element t = Ooxml.child(r, "t");
                        if (t != null) line.append(t.getTextContent());
                    }
                }
                String text = line.toString().trim();
                if (text.isEmpty()) continue;
                Element pPr = Ooxml.child(p, "pPr");
                int lvl = (int) Math.max(0, Ooxml.longAttr(pPr, "lvl", 0));
                boolean bullet = Ooxml.child(pPr, "buNone") == null
                        && (bulletsByDefault || Ooxml.child(pPr, "buChar") != null || Ooxml.child(pPr, "buAutoNum") != null);
                sb.append(repeat(' ', lvl * 2)).append(bullet ? "- " : "").append(text).append('\n');
            }
            return sb.toString();
        }

        private static String table(Element tbl) {
            StringBuilder sb = new StringBuilder();
            int r = 0;
            for (Element tr : Ooxml.children(tbl, "tr")) {
                sb.append('|');
                int cols = 0;
                for (Element tc : Ooxml.children(tr, "tc")) {
                    StringBuilder t = new StringBuilder();
                    for (Element p : Ooxml.all(tc, "p")) {
                        StringBuilder line = new StringBuilder();
                        for (Element te : Ooxml.all(p, "t")) line.append(te.getTextContent());
                        if (line.length() > 0) t.append(t.length() > 0 ? "\n" : "").append(line);
                    }
                    sb.append(' ').append(cell(t.toString())).append(" |");
                    cols++;
                }
                sb.append('\n');
                if (r++ == 0) {
                    sb.append('|');
                    for (int i = 0; i < cols; i++) sb.append(" --- |");
                    sb.append('\n');
                }
            }
            return sb.toString();
        }

        /** A chart's title and series names, from its chart part. */
        private String chart(Element frame, String part) throws IOException {
            Element c = null;
            for (Element e : Ooxml.all(frame, "chart")) c = e;
            String path = c == null ? null : mPkg.rels(part).get(Ooxml.relId(c));
            Document chart = path == null ? null : mPkg.xml(path);
            if (chart == null) return "[chart]";
            StringBuilder sb = new StringBuilder("[chart");
            Element title = Ooxml.child(Ooxml.child(chart.getDocumentElement(), "chart"), "title");
            if (title != null) {
                StringBuilder t = new StringBuilder();
                for (Element te : Ooxml.all(title, "t")) t.append(te.getTextContent());
                if (t.length() > 0) sb.append(": ").append(t);
            }
            List<String> series = new ArrayList<>();
            for (Element ser : Ooxml.all(chart.getDocumentElement(), "ser")) {
                Element v = null;
                for (Element e : Ooxml.all(Ooxml.child(ser, "tx"), "v")) v = e;
                if (v != null) series.add(v.getTextContent());
            }
            if (!series.isEmpty()) sb.append("; series: ").append(join(series));
            return sb.append(']').toString();
        }
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) sb.append(sb.length() > 0 ? ", " : "").append(s);
        return sb.toString();
    }
}
