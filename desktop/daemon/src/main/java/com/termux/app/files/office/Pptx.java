package com.termux.app.files.office;

import com.termux.agent.core.office.Ooxml;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A presentation as HTML: each slide at its real size and layout (shapes, text, pictures,
 * tables), scaled to the screen. Positions missing on a slide come from its layout and master,
 * colors from the theme, default text sizes from the master's text styles.
 */
final class Pptx {

    /** Slides are laid out this many CSS px wide, then scaled to fit. */
    private static final double WIDTH = 960;
    private static final int MAX_SLIDES = 300;

    private final Ooxml mPkg;
    private long mCx = 12192000;
    private long mCy = 6858000;
    private double mScale;

    private Pptx(Ooxml pkg) {
        mPkg = pkg;
    }

    /** The parts behind one slide: its layout and master, their placeholders, the theme. */
    private final class Context {
        String part;
        Element layout;
        String layoutPart;
        Element master;
        String masterPart;
        final Map<String, String> theme = new HashMap<>();
        /** "title", "body", "other" to sizes in points per level (index 0 = level 1). */
        final Map<String, double[]> sizes = new HashMap<>();
        final Map<String, String> textColors = new HashMap<>();
    }

    static String render(Ooxml pkg) throws IOException {
        Pptx p = new Pptx(pkg);
        String pres = pkg.relOfType("", "/officeDocument");
        if (pres == null) {
            pres = "ppt/presentation.xml";
        }
        Document d = pkg.xml(pres);
        if (d == null) {
            throw new IOException("not a PowerPoint presentation");
        }
        Element size = Ooxml.child(d.getDocumentElement(), "sldSz");
        p.mCx = Math.max(1, Ooxml.longAttr(size, "cx", p.mCx));
        p.mCy = Math.max(1, Ooxml.longAttr(size, "cy", p.mCy));
        p.mScale = WIDTH / p.mCx;
        long height = Math.round(p.mCy * p.mScale);

        StringBuilder out = new StringBuilder();
        int n = 0;
        Map<String, Context> contexts = new HashMap<>();
        for (Element id : Ooxml.all(d.getDocumentElement(), "sldId")) {
            if (n >= MAX_SLIDES) {
                out.append("<p class=note>Only the first ").append(MAX_SLIDES).append(" slides are shown.</p>");
                break;
            }
            String part = pkg.rels(pres).get(Ooxml.relId(id));
            Document slide = part == null ? null : pkg.xml(part);
            if (slide == null) {
                continue;
            }
            n++;
            boolean hidden = Ooxml.attr(slide.getDocumentElement(), "show").equals("0");
            out.append("<div class=wrap><div class=slide style=\"width:").append((long) WIDTH).append("px;height:").append(height)
                    .append("px\">");
            p.slide(part, slide.getDocumentElement(), contexts, out);
            out.append("</div></div><div class=num>").append(n).append(hidden ? " · hidden" : "").append("</div>");
        }
        String script = "<script>function fit(){var w=document.querySelectorAll('.wrap');for(var i=0;i<w.length;i++){"
                + "var s=w[i].firstChild,k=w[i].clientWidth/" + (long) WIDTH + ";s.style.transform='scale('+k+')';"
                + "w[i].style.height=(" + height + "*k)+'px';}}window.onresize=fit;fit();</script>";
        return OfficeHtml.page("pptx", out + script);
    }

    private void slide(String part, Element slide, Map<String, Context> contexts, StringBuilder out) throws IOException {
        Context c = new Context();
        c.part = part;
        c.layoutPart = mPkg.relOfType(part, "/slideLayout");
        Document layout = c.layoutPart == null ? null : mPkg.xml(c.layoutPart);
        c.layout = layout == null ? null : layout.getDocumentElement();
        c.masterPart = c.layoutPart == null ? null : mPkg.relOfType(c.layoutPart, "/slideMaster");
        Context shared = c.masterPart == null ? null : contexts.get(c.masterPart);
        Document master = c.masterPart == null ? null : mPkg.xml(c.masterPart);
        c.master = master == null ? null : master.getDocumentElement();
        if (shared != null) {
            c.theme.putAll(shared.theme);
            c.sizes.putAll(shared.sizes);
            c.textColors.putAll(shared.textColors);
        } else {
            readMaster(c);
            if (c.masterPart != null) {
                contexts.put(c.masterPart, c);
            }
        }

        String bg = background(slide, c);
        if (bg == null) bg = background(c.layout, c);
        if (bg == null) bg = background(c.master, c);
        out.append("<div class=bg style=\"background:").append(bg == null ? "#fff" : bg).append("\"></div>");
        // Master and layout decorations (not their placeholders) go behind the slide's shapes.
        if (c.master != null && !Ooxml.attr(c.layout, "showMasterSp").equals("0")
                && !Ooxml.attr(slide, "showMasterSp").equals("0")) {
            tree(Ooxml.path(c.master, "cSld", "spTree"), Transform.IDENTITY, c, c.masterPart, true, out);
        }
        if (c.layout != null && !Ooxml.attr(slide, "showMasterSp").equals("0")) {
            tree(Ooxml.path(c.layout, "cSld", "spTree"), Transform.IDENTITY, c, c.layoutPart, true, out);
        }
        tree(Ooxml.path(slide, "cSld", "spTree"), Transform.IDENTITY, c, part, false, out);
    }

    private void readMaster(Context c) throws IOException {
        String themePart = c.masterPart == null ? null : mPkg.relOfType(c.masterPart, "/theme");
        Document theme = themePart == null ? null : mPkg.xml(themePart);
        if (theme != null) {
            List<Element> schemes = Ooxml.all(theme.getDocumentElement(), "clrScheme");
            if (!schemes.isEmpty()) {
                for (Element e : Ooxml.children(schemes.get(0), null)) {
                    Element srgb = Ooxml.child(e, "srgbClr"), sys = Ooxml.child(e, "sysClr");
                    String v = srgb != null ? Ooxml.attr(srgb, "val") : sys != null ? Ooxml.attr(sys, "lastClr") : "";
                    if (Ooxml.hexColor(v) != null) {
                        c.theme.put(e.getLocalName(), v);
                    }
                }
            }
        }
        // The master's color map (bg1 -> lt1 ...); the usual one when absent.
        Element map = Ooxml.child(c.master, "clrMap");
        String[][] defaults = {{"bg1", "lt1"}, {"tx1", "dk1"}, {"bg2", "lt2"}, {"tx2", "dk2"}};
        for (String[] d : defaults) {
            String to = map == null ? d[1] : Ooxml.attr(map, d[0]);
            String v = c.theme.get(to.isEmpty() ? d[1] : to);
            if (v != null) c.theme.put(d[0], v);
        }
        Element styles = Ooxml.child(c.master, "txStyles");
        String[][] kinds = {{"title", "titleStyle"}, {"body", "bodyStyle"}, {"other", "otherStyle"}};
        for (String[] k : kinds) {
            Element style = Ooxml.child(styles, k[1]);
            double[] sizes = new double[9];
            for (int i = 0; i < 9; i++) {
                Element def = Ooxml.path(style, "lvl" + (i + 1) + "pPr", "defRPr");
                long sz = Ooxml.longAttr(def, "sz", 0);
                sizes[i] = sz > 0 ? sz / 100.0 : i > 0 ? sizes[i - 1] : k[0].equals("title") ? 44 : k[0].equals("body") ? 28 : 18;
                if (i == 0) {
                    String color = color(def, c);
                    if (color != null) c.textColors.put(k[0], color);
                }
            }
            c.sizes.put(k[0], sizes);
        }
    }

    private String background(Element root, Context c) {
        Element bgPr = Ooxml.path(root, "cSld", "bg", "bgPr");
        if (bgPr == null) {
            return null;
        }
        String solid = color(bgPr, c);
        if (solid != null) {
            return solid;
        }
        Element grad = Ooxml.child(bgPr, "gradFill");
        if (grad != null) {
            StringBuilder sb = new StringBuilder("linear-gradient(180deg");
            for (Element gs : Ooxml.all(grad, "gs")) {
                String col = colorOf(gs, c);
                if (col != null) sb.append(',').append(col).append(' ').append(Ooxml.longAttr(gs, "pos", 0) / 1000).append('%');
            }
            return sb.append(')').toString();
        }
        return null;
    }

    // ---- Shapes ------------------------------------------------------------------------------

    /** Maps a group's child coordinates to slide coordinates. */
    private static final class Transform {
        static final Transform IDENTITY = new Transform(0, 0, 0, 0, 1, 1);
        final double ox, oy, cx, cy, sx, sy;

        Transform(double ox, double oy, double cx, double cy, double sx, double sy) {
            this.ox = ox;
            this.oy = oy;
            this.cx = cx;
            this.cy = cy;
            this.sx = sx;
            this.sy = sy;
        }

        double[] map(double x, double y, double w, double h) {
            return new double[]{ox + (x - cx) * sx, oy + (y - cy) * sy, w * sx, h * sy};
        }

        Transform then(double[] off, double[] chOff, double[] ext, double[] chExt) {
            double[] at = map(off[0], off[1], ext[0], ext[1]);
            double ksx = chExt[0] > 0 ? at[2] / chExt[0] : sx, ksy = chExt[1] > 0 ? at[3] / chExt[1] : sy;
            return new Transform(at[0], at[1], chOff[0], chOff[1], ksx, ksy);
        }
    }

    private void tree(Element spTree, Transform t, Context c, String part, boolean decorationsOnly, StringBuilder out)
            throws IOException {
        for (Element e : Ooxml.children(spTree, null)) {
            String name = e.getLocalName();
            if (decorationsOnly && placeholder(e) != null) {
                continue;
            }
            switch (name) {
                case "sp":
                    shape(e, t, c, part, out);
                    break;
                case "pic":
                    picture(e, t, c, part, out);
                    break;
                case "grpSp": {
                    Element x = Ooxml.path(e, "grpSpPr", "xfrm");
                    Transform inner = x == null ? t : t.then(pair(Ooxml.child(x, "off"), "x", "y"), pair(Ooxml.child(x, "chOff"), "x", "y"),
                            pair(Ooxml.child(x, "ext"), "cx", "cy"), pair(Ooxml.child(x, "chExt"), "cx", "cy"));
                    tree(e, inner, c, part, decorationsOnly, out);
                    break;
                }
                case "graphicFrame":
                    frame(e, t, c, part, out);
                    break;
                case "AlternateContent": {
                    Element fallback = Ooxml.child(e, "Fallback");
                    if (fallback != null) tree(fallback, t, c, part, decorationsOnly, out);
                    break;
                }
                default:
                    break;
            }
        }
    }

    private static double[] pair(Element e, String a, String b) {
        return new double[]{Ooxml.longAttr(e, a, 0), Ooxml.longAttr(e, b, 0)};
    }

    private static Element placeholder(Element shape) {
        for (String nv : new String[]{"nvSpPr", "nvPicPr", "nvGraphicFramePr", "nvGrpSpPr"}) {
            Element ph = Ooxml.path(shape, nv, "nvPr", "ph");
            if (ph != null) {
                return ph;
            }
        }
        return null;
    }

    private static String phType(Element ph) {
        if (ph == null) return null;
        String t = Ooxml.attr(ph, "type");
        return t.isEmpty() ? "body" : t;
    }

    /** The position of a shape in EMU: its own, else its placeholder's in the layout or master. */
    private double[] rect(Element xfrm, Element ph, Context c, Transform t) {
        if (xfrm != null && Ooxml.child(xfrm, "off") != null) {
            double[] off = pair(Ooxml.child(xfrm, "off"), "x", "y"), ext = pair(Ooxml.child(xfrm, "ext"), "cx", "cy");
            return t.map(off[0], off[1], ext[0], ext[1]);
        }
        if (ph == null) {
            return null;
        }
        for (Element root : new Element[]{c.layout, c.master}) {
            Element match = findPlaceholder(root, ph, root == c.layout);
            Element x = match == null ? null : Ooxml.path(match, "spPr", "xfrm");
            if (x != null && Ooxml.child(x, "off") != null) {
                double[] off = pair(Ooxml.child(x, "off"), "x", "y"), ext = pair(Ooxml.child(x, "ext"), "cx", "cy");
                return new double[]{off[0], off[1], ext[0], ext[1]};
            }
        }
        return null;
    }

    private static Element findPlaceholder(Element root, Element ph, boolean byIndex) {
        Element tree = Ooxml.path(root, "cSld", "spTree");
        if (tree == null) return null;
        String idx = Ooxml.attr(ph, "idx"), type = phType(ph);
        Element byType = null;
        for (Element sp : Ooxml.all(tree, "sp")) {
            Element other = placeholder(sp);
            if (other == null) continue;
            if (byIndex && !idx.isEmpty() && idx.equals(Ooxml.attr(other, "idx"))) return sp;
            String ot = phType(other);
            if (byType == null && (ot.equals(type) || type.equals("ctrTitle") && ot.equals("title")
                    || type.equals("subTitle") && ot.equals("body") || type.equals("obj") && ot.equals("body"))) {
                byType = sp;
            }
        }
        return byType;
    }

    private void box(double[] r, StringBuilder css) {
        css.append("left:").append(px(r[0])).append("px;top:").append(px(r[1])).append("px;width:").append(px(r[2]))
                .append("px;height:").append(px(r[3])).append("px;");
    }

    private String px(double emu) {
        return String.format(Locale.ROOT, "%.1f", emu * mScale);
    }

    private void shape(Element sp, Transform t, Context c, String part, StringBuilder out) throws IOException {
        Element ph = placeholder(sp);
        Element spPr = Ooxml.child(sp, "spPr");
        double[] r = rect(Ooxml.child(spPr, "xfrm"), ph, c, t);
        if (r == null) {
            return;
        }
        StringBuilder css = new StringBuilder();
        box(r, css);
        String fill = Ooxml.child(spPr, "noFill") != null ? null : color(spPr, c);
        if (fill == null && Ooxml.child(spPr, "noFill") == null) {
            fill = colorOf(Ooxml.path(sp, "style", "fillRef"), c); // theme style of drawn shapes
            if (ph != null || Ooxml.path(sp, "nvSpPr", "cNvSpPr") != null && "1".equals(Ooxml.attr(Ooxml.path(sp, "nvSpPr", "cNvSpPr"), "txBox"))) {
                fill = null;
            }
        }
        if (fill != null) css.append("background:").append(fill).append(';');
        Element ln = Ooxml.child(spPr, "ln");
        if (ln != null && Ooxml.child(ln, "noFill") == null) {
            String lc = color(ln, c);
            if (lc != null) {
                double w = Math.max(1, Ooxml.longAttr(ln, "w", 12700) * mScale);
                css.append("border:").append(String.format(Locale.ROOT, "%.1f", w)).append("px solid ").append(lc).append(';');
            }
        }
        String geom = Ooxml.attr(Ooxml.child(spPr, "prstGeom"), "prst");
        if (geom.equals("ellipse")) css.append("border-radius:50%;");
        else if (geom.equals("roundRect")) css.append("border-radius:").append(px(Math.min(r[2], r[3]) * 0.16)).append("px;");
        long rot = Ooxml.longAttr(Ooxml.child(spPr, "xfrm"), "rot", 0);
        if (rot != 0) css.append("transform:rotate(").append(rot / 60000.0).append("deg);");

        Element txBody = Ooxml.child(sp, "txBody");
        out.append("<div class=sh style=\"").append(css).append("\">");
        if (txBody != null) {
            text(txBody, ph, c, part, sp, out);
        }
        out.append("</div>");
    }

    private void text(Element txBody, Element ph, Context c, String part, Element shape, StringBuilder out) throws IOException {
        Element bodyPr = Ooxml.child(txBody, "bodyPr");
        String anchor = Ooxml.attr(bodyPr, "anchor");
        if (anchor.isEmpty() && ph != null) {
            String type = phType(ph);
            anchor = type.equals("title") ? "ctr" : type.equals("ctrTitle") ? "b" : "t";
            // The layout may set it.
            Element match = findPlaceholder(c.layout, ph, true);
            String a = Ooxml.attr(Ooxml.path(match, "txBody", "bodyPr"), "anchor");
            if (!a.isEmpty()) anchor = a;
        }
        double fontScale = 1;
        Element fit = Ooxml.child(bodyPr, "normAutofit");
        if (fit != null && !Ooxml.attr(fit, "fontScale").isEmpty()) {
            fontScale = Ooxml.longAttr(fit, "fontScale", 100000) / 100000.0;
        }
        double li = Ooxml.longAttr(bodyPr, "lIns", 91440), ri = Ooxml.longAttr(bodyPr, "rIns", 91440);
        double ti = Ooxml.longAttr(bodyPr, "tIns", 45720), bi = Ooxml.longAttr(bodyPr, "bIns", 45720);
        out.append("<div class=tx style=\"justify-content:")
                .append(anchor.equals("ctr") ? "center" : anchor.equals("b") ? "flex-end" : "flex-start")
                .append(";padding:").append(px(ti)).append("px ").append(px(ri)).append("px ").append(px(bi)).append("px ").append(px(li))
                .append("px\">");

        String type = ph == null ? null : phType(ph);
        String kind = type == null ? "other" : type.equals("subTitle") || type.equals("body") || type.equals("obj") ? "body"
                : type.equals("title") || type.equals("ctrTitle") ? "title" : "other";
        boolean bulletsByDefault = ph != null && (phType(ph).equals("body") || phType(ph).equals("obj"));
        double[] sizes = c.sizes.get(kind);
        if (sizes == null) sizes = new double[]{18, 18, 18, 18, 18, 18, 18, 18, 18};
        if (kind.equals("body") && ph != null && phType(ph).equals("subTitle")) {
            sizes = scaleAll(sizes, 0.75);
        }
        String defaultColor = c.textColors.get(kind);
        if (defaultColor == null) defaultColor = c.theme.containsKey("tx1") ? "#" + c.theme.get("tx1") : "#000";
        Element lstStyle = Ooxml.child(txBody, "lstStyle");
        int[] counters = new int[9];
        for (Element p : Ooxml.children(txBody, "p")) {
            Element pPr = Ooxml.child(p, "pPr");
            int lvl = (int) Math.max(0, Math.min(8, Ooxml.longAttr(pPr, "lvl", 0)));
            double size = sizes[lvl];
            long own = Ooxml.longAttr(Ooxml.path(lstStyle, "lvl" + (lvl + 1) + "pPr", "defRPr"), "sz", 0);
            if (own > 0) size = own / 100.0;
            String algn = Ooxml.attr(pPr, "algn");
            StringBuilder runs = new StringBuilder();
            boolean any = false;
            for (Element r : Ooxml.children(p, null)) {
                String n = r.getLocalName();
                if (n.equals("br")) {
                    runs.append("<br>");
                    continue;
                }
                if (!n.equals("r") && !n.equals("fld")) continue;
                Element t = Ooxml.child(r, "t");
                String s = t == null ? "" : t.getTextContent();
                if (s.isEmpty()) continue;
                any = true;
                Element rPr = Ooxml.child(r, "rPr");
                long sz = Ooxml.longAttr(rPr, "sz", 0);
                double runSize = (sz > 0 ? sz / 100.0 : size) * fontScale;
                StringBuilder rs = new StringBuilder("font-size:").append(String.format(Locale.ROOT, "%.1f", runSize * 12700 * mScale)).append("px;");
                if (Ooxml.attr(rPr, "b").equals("1")) rs.append("font-weight:bold;");
                if (Ooxml.attr(rPr, "i").equals("1")) rs.append("font-style:italic;");
                String u = Ooxml.attr(rPr, "u");
                if (!u.isEmpty() && !u.equals("none")) rs.append("text-decoration:underline;");
                String col = color(rPr, c);
                if (col != null) rs.append("color:").append(col).append(';');
                String link = null;
                Element click = Ooxml.child(rPr, "hlinkClick");
                if (click != null) link = Ooxml.safeUrl(mPkg.rels(part).get(Ooxml.relId(click)));
                if (link != null) runs.append("<a href=\"").append(Ooxml.esc(link)).append("\">");
                runs.append("<span style=\"").append(rs).append("\">").append(Ooxml.esc(s)).append("</span>");
                if (link != null) runs.append("</a>");
            }
            double sizePx = size * fontScale * 12700 * mScale;
            StringBuilder ps = new StringBuilder("color:").append(defaultColor).append(";font-size:")
                    .append(String.format(Locale.ROOT, "%.1f", sizePx)).append("px;");
            if (algn.equals("ctr")) ps.append("text-align:center;");
            else if (algn.equals("r")) ps.append("text-align:right;");
            else if (algn.equals("just")) ps.append("text-align:justify;");
            String bullet = null;
            if (any) {
                Element buChar = Ooxml.child(pPr, "buChar"), buAuto = Ooxml.child(pPr, "buAutoNum");
                if (Ooxml.child(pPr, "buNone") == null) {
                    if (buAuto != null) {
                        bullet = (++counters[lvl]) + ".";
                    } else if (buChar != null) {
                        bullet = Ooxml.esc(Ooxml.attr(buChar, "char"));
                    } else if (bulletsByDefault) {
                        bullet = lvl % 2 == 0 ? "•" : "–";
                    }
                }
            }
            if (bullet != null || lvl > 0) {
                ps.append("padding-left:").append(String.format(Locale.ROOT, "%.1f", sizePx * (1.2 + lvl * 1.4))).append("px;");
            }
            out.append("<p style=\"").append(ps).append("\">");
            if (bullet != null) {
                out.append("<span class=bu style=\"margin-left:-").append(String.format(Locale.ROOT, "%.1f", sizePx * 1.1))
                        .append("px;width:").append(String.format(Locale.ROOT, "%.1f", sizePx * 1.1)).append("px\">").append(bullet).append("</span>");
            }
            out.append(runs.length() == 0 ? "&nbsp;" : runs).append("</p>");
        }
        out.append("</div>");
    }

    private static double[] scaleAll(double[] a, double k) {
        double[] b = new double[a.length];
        for (int i = 0; i < a.length; i++) b[i] = a[i] * k;
        return b;
    }

    private void picture(Element pic, Transform t, Context c, String part, StringBuilder out) throws IOException {
        double[] r = rect(Ooxml.path(pic, "spPr", "xfrm"), placeholder(pic), c, t);
        Element blip = Ooxml.path(pic, "blipFill", "blip");
        if (r == null || blip == null) {
            return;
        }
        String url = mPkg.imageDataUrl(mPkg.rels(part).get(Ooxml.attr(blip, "embed")));
        StringBuilder css = new StringBuilder();
        box(r, css);
        if (url == null) {
            out.append("<div class=\"sh missing\" style=\"").append(css).append("\">image</div>");
        } else {
            out.append("<img class=sh style=\"").append(css).append("\" src=\"").append(url).append("\">");
        }
    }

    private void frame(Element frame, Transform t, Context c, String part, StringBuilder out) throws IOException {
        double[] r = rect(Ooxml.child(frame, "xfrm"), placeholder(frame), c, t);
        if (r == null) {
            return;
        }
        StringBuilder css = new StringBuilder();
        box(r, css);
        Element data = Ooxml.path(frame, "graphic", "graphicData");
        Element tbl = Ooxml.child(data, "tbl");
        if (tbl == null) {
            String uri = Ooxml.attr(data, "uri");
            String what = uri.contains("chart") ? "chart" : uri.contains("diagram") ? "diagram" : "object";
            out.append("<div class=\"sh missing\" style=\"").append(css).append("\">").append(what).append("</div>");
            return;
        }
        out.append("<div class=sh style=\"").append(css).append("\"><table class=ptbl>");
        double fontPx = 14 * 12700 * mScale;
        for (Element tr : Ooxml.children(tbl, "tr")) {
            out.append("<tr style=\"height:").append(px(Ooxml.longAttr(tr, "h", 0))).append("px\">");
            for (Element tc : Ooxml.children(tr, "tc")) {
                if (Ooxml.attr(tc, "hMerge").equals("1") || Ooxml.attr(tc, "vMerge").equals("1")) continue;
                out.append("<td");
                long span = Ooxml.longAttr(tc, "gridSpan", 1), rows = Ooxml.longAttr(tc, "rowSpan", 1);
                if (span > 1) out.append(" colspan=").append(span);
                if (rows > 1) out.append(" rowspan=").append(rows);
                String fill = color(Ooxml.child(tc, "tcPr"), c);
                out.append(" style=\"font-size:").append(String.format(Locale.ROOT, "%.1f", fontPx)).append("px;")
                        .append(fill != null ? "background:" + fill + ";" : "").append("\">");
                StringBuilder cell = new StringBuilder();
                for (Element p : Ooxml.all(tc, "p")) {
                    StringBuilder line = new StringBuilder();
                    for (Element tEl : Ooxml.all(p, "t")) line.append(tEl.getTextContent());
                    if (cell.length() > 0) cell.append("<br>");
                    cell.append(Ooxml.esc(line.toString()));
                }
                out.append(cell).append("</td>");
            }
            out.append("</tr>");
        }
        out.append("</table></div>");
    }

    // ---- Colors ------------------------------------------------------------------------------

    /** The solid fill color of a properties element (spPr, rPr, ln, bgPr, tcPr), as CSS. */
    private String color(Element props, Context c) {
        return colorOf(Ooxml.child(props, "solidFill"), c);
    }

    /** A color inside {@code holder} (srgbClr, schemeClr, sysClr) with its modifiers. */
    private static String colorOf(Element holder, Context c) {
        if (holder == null) return null;
        String hex = null;
        Element e = null;
        for (Element k : Ooxml.children(holder, null)) {
            switch (k.getLocalName()) {
                case "srgbClr":
                    hex = Ooxml.attr(k, "val");
                    e = k;
                    break;
                case "sysClr":
                    hex = Ooxml.attr(k, "lastClr");
                    e = k;
                    break;
                case "schemeClr": {
                    String name = Ooxml.attr(k, "val");
                    hex = c.theme.get(name);
                    if (hex == null && name.equals("phClr")) hex = c.theme.get("accent1");
                    e = k;
                    break;
                }
                case "prstClr": {
                    String v = Ooxml.attr(k, "val");
                    hex = v.equals("white") ? "FFFFFF" : v.equals("black") ? "000000" : null;
                    e = k;
                    break;
                }
                default:
                    break;
            }
            if (e != null) break;
        }
        if (hex == null || Ooxml.hexColor(hex) == null) return null;
        int rgb = Integer.parseInt(hex, 16);
        double lumMod = 1, lumOff = 0, alpha = 1;
        double shade = -1, tint = -1;
        for (Element m : Ooxml.children(e, null)) {
            double v = Ooxml.longAttr(m, "val", 100000) / 100000.0;
            switch (m.getLocalName()) {
                case "lumMod": lumMod = v; break;
                case "lumOff": lumOff = v; break;
                case "alpha": alpha = v; break;
                case "shade": shade = v; break;
                case "tint": tint = v; break;
                default: break;
            }
        }
        double r = (rgb >> 16 & 255) / 255.0, g = (rgb >> 8 & 255) / 255.0, b = (rgb & 255) / 255.0;
        if (lumMod != 1 || lumOff != 0) {
            double[] hsl = hsl(r, g, b);
            hsl[2] = Math.max(0, Math.min(1, hsl[2] * lumMod + lumOff));
            double[] back = rgb(hsl[0], hsl[1], hsl[2]);
            r = back[0];
            g = back[1];
            b = back[2];
        }
        if (shade >= 0) { r *= shade; g *= shade; b *= shade; }
        if (tint >= 0) { r = 1 - (1 - r) * tint; g = 1 - (1 - g) * tint; b = 1 - (1 - b) * tint; }
        return String.format(Locale.ROOT, "rgba(%d,%d,%d,%.2f)", Math.round(r * 255), Math.round(g * 255), Math.round(b * 255), alpha);
    }

    private static double[] hsl(double r, double g, double b) {
        double max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b)), l = (max + min) / 2, h = 0, s = 0;
        if (max != min) {
            double d = max - min;
            s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
            if (max == r) h = (g - b) / d + (g < b ? 6 : 0);
            else if (max == g) h = (b - r) / d + 2;
            else h = (r - g) / d + 4;
            h /= 6;
        }
        return new double[]{h, s, l};
    }

    private static double[] rgb(double h, double s, double l) {
        if (s == 0) return new double[]{l, l, l};
        double q = l < 0.5 ? l * (1 + s) : l + s - l * s, p = 2 * l - q;
        return new double[]{hue(p, q, h + 1.0 / 3), hue(p, q, h), hue(p, q, h - 1.0 / 3)};
    }

    private static double hue(double p, double q, double t) {
        if (t < 0) t += 1;
        if (t > 1) t -= 1;
        if (t < 1.0 / 6) return p + (q - p) * 6 * t;
        if (t < 1.0 / 2) return q;
        if (t < 2.0 / 3) return p + (q - p) * (2.0 / 3 - t) * 6;
        return p;
    }
}
