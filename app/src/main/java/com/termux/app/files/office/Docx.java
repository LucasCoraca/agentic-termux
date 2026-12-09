package com.termux.app.files.office;

import com.termux.agent.core.office.Ooxml;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A Word document as HTML: headings, paragraphs, runs, lists, tables, images, links. */
final class Docx {

    private final Ooxml mPkg;
    private final StringBuilder mOut = new StringBuilder();
    /** Style id to {heading level (0: none), name}. */
    private final Map<String, Integer> mHeadings = new HashMap<>();
    /** numId to abstractNumId, and "abstract:level" to numFmt. */
    private final Map<String, String> mNumAbstract = new HashMap<>();
    private final Map<String, String> mNumFormats = new HashMap<>();
    /** Counters per "numId:level" for numbered lists. */
    private final Map<String, Integer> mCounters = new HashMap<>();
    private String mPart = "word/document.xml";
    private int mBlocks;
    private boolean mCut;

    private static final int MAX_BLOCKS = 20000;

    private Docx(Ooxml pkg) {
        mPkg = pkg;
    }

    static String render(Ooxml pkg) throws IOException {
        Docx d = new Docx(pkg);
        String main = pkg.relOfType("", "/officeDocument");
        if (main != null && pkg.has(main)) {
            d.mPart = main;
        }
        Document doc = pkg.xml(d.mPart);
        if (doc == null) {
            throw new IOException("not a Word document");
        }
        d.readStyles();
        d.readNumbering();
        d.body(Ooxml.child(doc.getDocumentElement(), "body"));
        if (d.mCut) {
            d.mOut.append("<p class=note>The rest of the document is not shown.</p>");
        }
        return OfficeHtml.page("docx", "<div class=paper>" + d.mOut + "</div>");
    }

    private void readStyles() throws IOException {
        String path = mPkg.relOfType(mPart, "/styles");
        Document styles = path == null ? null : mPkg.xml(path);
        if (styles == null) {
            return;
        }
        for (Element s : Ooxml.all(styles.getDocumentElement(), "style")) {
            String name = Ooxml.attr(Ooxml.child(s, "name"), "val").toLowerCase(Locale.ROOT);
            int level = 0;
            if (name.equals("title")) {
                level = 1;
            } else if (name.matches("heading \\d")) {
                level = Math.min(6, Integer.parseInt(name.substring(8)) + 1);
            } else {
                Element outline = Ooxml.path(s, "pPr", "outlineLvl");
                if (outline != null) {
                    try {
                        level = Math.min(6, Integer.parseInt(Ooxml.attr(outline, "val")) + 2);
                    } catch (NumberFormatException ignored) {
                        level = 0;
                    }
                }
            }
            if (level > 0) {
                mHeadings.put(Ooxml.attr(s, "styleId"), level);
            }
        }
    }

    private void readNumbering() throws IOException {
        String path = mPkg.relOfType(mPart, "/numbering");
        Document n = path == null ? null : mPkg.xml(path);
        if (n == null) {
            return;
        }
        for (Element a : Ooxml.all(n.getDocumentElement(), "abstractNum")) {
            String id = Ooxml.attr(a, "abstractNumId");
            for (Element lvl : Ooxml.children(a, "lvl")) {
                mNumFormats.put(id + ":" + Ooxml.attr(lvl, "ilvl"), Ooxml.attr(Ooxml.child(lvl, "numFmt"), "val"));
            }
        }
        for (Element num : Ooxml.children(n.getDocumentElement(), "num")) {
            mNumAbstract.put(Ooxml.attr(num, "numId"), Ooxml.attr(Ooxml.child(num, "abstractNumId"), "val"));
        }
    }

    private void body(Element parent) throws IOException {
        for (Element e : Ooxml.children(parent, null)) {
            if (++mBlocks > MAX_BLOCKS) {
                mCut = true;
                return;
            }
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
        StringBuilder content = new StringBuilder();
        inline(p, content);
        String css = "";
        String jc = Ooxml.attr(Ooxml.child(pPr, "jc"), "val");
        if (jc.equals("center") || jc.equals("right") || jc.equals("both")) {
            css = "text-align:" + (jc.equals("both") ? "justify" : jc) + ";";
        }
        Element numPr = Ooxml.child(pPr, "numPr");
        if (numPr != null && heading == null) {
            String numId = Ooxml.attr(Ooxml.child(numPr, "numId"), "val");
            int level = 0;
            try {
                level = Integer.parseInt(Ooxml.attr(Ooxml.child(numPr, "ilvl"), "val"));
            } catch (NumberFormatException ignored) {
                level = 0;
            }
            if (!numId.equals("0")) {
                mOut.append("<div class=li style=\"").append(css).append("margin-left:").append(1.6 * (level + 1))
                        .append("em\"><span class=marker>").append(marker(numId, level)).append("</span>")
                        .append(content.length() == 0 ? "&nbsp;" : content).append("</div>");
                return;
            }
        }
        String tag = heading != null ? "h" + heading : "p";
        mOut.append('<').append(tag);
        if (!css.isEmpty()) {
            mOut.append(" style=\"").append(css).append('"');
        }
        mOut.append('>').append(content.length() == 0 ? "&nbsp;" : content).append("</").append(tag).append('>');
    }

    private String marker(String numId, int level) {
        String abs = mNumAbstract.get(numId);
        String fmt = abs == null ? null : mNumFormats.get(abs + ":" + level);
        if (fmt == null) {
            fmt = "bullet";
        }
        // A new item resets the deeper levels' numbering.
        for (int l = level + 1; l < 9; l++) {
            mCounters.remove(numId + ":" + l);
        }
        if (fmt.equals("bullet") || fmt.equals("none") || fmt.isEmpty()) {
            return level % 2 == 0 ? "•" : "◦";
        }
        Integer last = mCounters.get(numId + ":" + level); // (getOrDefault needs Android 7)
        int n = (last == null ? 0 : last) + 1;
        mCounters.put(numId + ":" + level, n);
        switch (fmt) {
            case "lowerLetter": return letters(n, false) + ".";
            case "upperLetter": return letters(n, true) + ".";
            case "lowerRoman": return roman(n).toLowerCase(Locale.ROOT) + ".";
            case "upperRoman": return roman(n) + ".";
            default: return n + ".";
        }
    }

    /** Runs, links, images and breaks of a paragraph (or a hyperlink in it). */
    private void inline(Element parent, StringBuilder out) throws IOException {
        for (Element e : Ooxml.children(parent, null)) {
            switch (e.getLocalName()) {
                case "r":
                    run(e, out);
                    break;
                case "hyperlink": {
                    String url = Ooxml.safeUrl(mPkg.rels(mPart).get(Ooxml.relId(e)));
                    if (url != null) {
                        out.append("<a href=\"").append(Ooxml.esc(url)).append("\">");
                    }
                    inline(e, out);
                    if (url != null) {
                        out.append("</a>");
                    }
                    break;
                }
                case "ins":
                case "smartTag":
                case "fldSimple":
                case "customXml":
                    inline(e, out);
                    break;
                case "sdt":
                    inline(Ooxml.child(e, "sdtContent"), out);
                    break;
                default:
                    break; // deleted text, bookmarks, proofing marks
            }
        }
    }

    private void run(Element r, StringBuilder out) throws IOException {
        Element rPr = Ooxml.child(r, "rPr");
        StringBuilder text = new StringBuilder();
        for (Element e : Ooxml.children(r, null)) {
            switch (e.getLocalName()) {
                case "t":
                    text.append(Ooxml.esc(e.getTextContent()));
                    break;
                case "tab":
                    text.append("&emsp;");
                    break;
                case "br":
                case "cr":
                    text.append("<br>");
                    break;
                case "noBreakHyphen":
                    text.append("&#8209;");
                    break;
                case "drawing":
                case "pict":
                    for (Element blip : Ooxml.all(e, "blip")) {
                        image(Ooxml.attr(blip, "embed"), e, text);
                    }
                    for (Element img : Ooxml.all(e, "imagedata")) {
                        image(Ooxml.attr(img, "id"), e, text);
                    }
                    break;
                default:
                    break;
            }
        }
        if (text.length() == 0) {
            return;
        }
        StringBuilder css = new StringBuilder();
        if (rPr != null) {
            String color = Ooxml.hexColor(Ooxml.attr(Ooxml.child(rPr, "color"), "val"));
            if (color != null) css.append("color:").append(color).append(';');
            String hl = Ooxml.attr(Ooxml.child(rPr, "highlight"), "val");
            if (!hl.isEmpty() && !hl.equals("none")) css.append("background:").append(hl.replaceAll("[^A-Za-z]", "")).append(';');
            String shade = Ooxml.hexColor(Ooxml.attr(Ooxml.child(rPr, "shd"), "fill"));
            if (shade != null && !shade.equalsIgnoreCase("#FFFFFF")) css.append("background:").append(shade).append(';');
            long size = Ooxml.longAttr(Ooxml.child(rPr, "sz"), "val", 0);
            if (size > 0 && size != 22 && size != 24) css.append("font-size:").append(size / 2.0).append("pt;");
            String va = Ooxml.attr(Ooxml.child(rPr, "vertAlign"), "val");
            if (va.equals("superscript")) css.append("vertical-align:super;font-size:smaller;");
            if (va.equals("subscript")) css.append("vertical-align:sub;font-size:smaller;");
        }
        String open = "", close = "";
        if (rPr != null) {
            if (Ooxml.on(Ooxml.child(rPr, "b"))) { open += "<b>"; close = "</b>" + close; }
            if (Ooxml.on(Ooxml.child(rPr, "i"))) { open += "<i>"; close = "</i>" + close; }
            String u = Ooxml.attr(Ooxml.child(rPr, "u"), "val");
            if (Ooxml.child(rPr, "u") != null && !u.equals("none")) { open += "<u>"; close = "</u>" + close; }
            if (Ooxml.on(Ooxml.child(rPr, "strike")) || Ooxml.on(Ooxml.child(rPr, "dstrike"))) { open += "<s>"; close = "</s>" + close; }
        }
        if (css.length() > 0) {
            out.append("<span style=\"").append(css).append("\">").append(open).append(text).append(close).append("</span>");
        } else {
            out.append(open).append(text).append(close);
        }
    }

    private void image(String relId, Element drawing, StringBuilder out) throws IOException {
        String url = mPkg.imageDataUrl(mPkg.rels(mPart).get(relId));
        if (url == null) {
            out.append("<span class=missing>[image]</span>");
            return;
        }
        Element extent = Ooxml.all(drawing, "extent").isEmpty() ? null : Ooxml.all(drawing, "extent").get(0);
        long cx = Ooxml.longAttr(extent, "cx", 0);
        // EMU to CSS px: 914400 per inch, 96 px per inch.
        String width = cx > 0 ? " style=\"width:" + Math.round(cx / 9525.0) + "px\"" : "";
        out.append("<img src=\"").append(url).append('"').append(width).append(">");
    }

    private void table(Element tbl) throws IOException {
        mOut.append("<table>");
        for (Element tr : Ooxml.children(tbl, "tr")) {
            mOut.append("<tr>");
            for (Element tc : Ooxml.children(tr, null)) {
                List<Element> cells;
                if (tc.getLocalName().equals("tc")) {
                    cells = java.util.Collections.singletonList(tc);
                } else if (tc.getLocalName().equals("sdt")) {
                    cells = Ooxml.children(Ooxml.child(tc, "sdtContent"), "tc");
                } else {
                    continue;
                }
                for (Element cell : cells) {
                    Element tcPr = Ooxml.child(cell, "tcPr");
                    Element vMerge = Ooxml.child(tcPr, "vMerge");
                    boolean continued = vMerge != null && !Ooxml.attr(vMerge, "val").equals("restart");
                    long span = Ooxml.longAttr(Ooxml.child(tcPr, "gridSpan"), "val", 1);
                    String fill = Ooxml.hexColor(Ooxml.attr(Ooxml.child(tcPr, "shd"), "fill"));
                    mOut.append("<td");
                    if (span > 1) mOut.append(" colspan=").append(span);
                    StringBuilder css = new StringBuilder();
                    if (continued) css.append("border-top-color:transparent;");
                    if (fill != null) css.append("background:").append(fill).append(';');
                    if (css.length() > 0) mOut.append(" style=\"").append(css).append('"');
                    mOut.append('>');
                    if (!continued) {
                        body(cell);
                    }
                    mOut.append("</td>");
                }
            }
            mOut.append("</tr>");
        }
        mOut.append("</table>");
    }

    private static String letters(int n, boolean upper) {
        StringBuilder sb = new StringBuilder();
        while (n > 0) {
            n--;
            sb.insert(0, (char) ((upper ? 'A' : 'a') + n % 26));
            n /= 26;
        }
        return sb.toString();
    }

    private static String roman(int n) {
        int[] v = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
        String[] s = {"M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length && n > 0; i++) {
            while (n >= v[i]) {
                sb.append(s[i]);
                n -= v[i];
            }
        }
        return sb.toString();
    }
}
