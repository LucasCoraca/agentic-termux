package com.termux.agent.core.office;

import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * An Office Open XML package (docx, xlsx, pptx): a zip of XML parts linked by relationships.
 * Plain Java (no Android classes) so it runs in unit tests.
 */
public final class Ooxml implements Closeable {

    /** Largest part read (uncompressed), against zip bombs. */
    private static final long MAX_PART = 40L * 1024 * 1024;
    /** Images embedded in one preview, in total. */
    private static final long MAX_IMAGES = 24L * 1024 * 1024;

    private final ZipFile mZip;
    private final Map<String, Map<String, String>> mRels = new HashMap<>();
    private long mImageBytes;

    public Ooxml(File file) throws IOException {
        mZip = new ZipFile(file);
    }

    @Override
    public void close() throws IOException {
        mZip.close();
    }

    public boolean has(String path) {
        return mZip.getEntry(path) != null;
    }

    public byte[] bytes(String path) throws IOException {
        ZipEntry e = mZip.getEntry(path);
        if (e == null) {
            return null;
        }
        if (e.getSize() > MAX_PART) {
            throw new IOException(path + " is too large");
        }
        try (InputStream in = mZip.getInputStream(e)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > MAX_PART) {
                    throw new IOException(path + " is too large");
                }
            }
            return out.toByteArray();
        }
    }

    /** A part parsed as XML, or null when it is missing. */
    public Document xml(String path) throws IOException {
        byte[] b = bytes(path);
        if (b == null) {
            return null;
        }
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            try {
                // Office XML has no DOCTYPE; refusing one rules out entity tricks.
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception ignored) {
                // Not supported by this parser.
            }
            f.setExpandEntityReferences(false);
            DocumentBuilder builder = f.newDocumentBuilder();
            return builder.parse(new ByteArrayInputStream(b));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("bad XML in " + path + ": " + e.getMessage(), e);
        }
    }

    /** Relationships of a part: id to the target's path in the package (or URL when external). */
    public Map<String, String> rels(String part) throws IOException {
        Map<String, String> cached = mRels.get(part);
        if (cached != null) {
            return cached;
        }
        Map<String, String> out = new HashMap<>();
        int slash = part.lastIndexOf('/');
        String dir = slash >= 0 ? part.substring(0, slash) : "";
        String name = slash >= 0 ? part.substring(slash + 1) : part;
        Document d = xml((dir.isEmpty() ? "" : dir + "/") + "_rels/" + name + ".rels");
        if (d != null) {
            for (Element r : all(d.getDocumentElement(), "Relationship")) {
                String target = r.getAttribute("Target");
                boolean external = "External".equals(r.getAttribute("TargetMode"));
                out.put(r.getAttribute("Id"), external ? target : resolve(dir, target));
                out.put("type:" + r.getAttribute("Id"), r.getAttribute("Type"));
            }
        }
        mRels.put(part, out);
        return out;
    }

    /** The first relationship target of a type ending in {@code typeSuffix}. */
    public String relOfType(String part, String typeSuffix) throws IOException {
        for (Map.Entry<String, String> e : rels(part).entrySet()) {
            if (e.getKey().startsWith("type:") && e.getValue().endsWith(typeSuffix)) {
                return rels(part).get(e.getKey().substring(5));
            }
        }
        return null;
    }

    public static String resolve(String dir, String target) {
        String path = target.startsWith("/") ? target.substring(1) : (dir.isEmpty() ? target : dir + "/" + target);
        List<String> parts = new ArrayList<>();
        for (String p : path.split("/")) {
            if (p.isEmpty() || p.equals(".")) {
                continue;
            }
            if (p.equals("..")) {
                if (!parts.isEmpty()) parts.remove(parts.size() - 1);
            } else {
                parts.add(p);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) sb.append('/');
            sb.append(p);
        }
        return sb.toString(); // (String.join needs Android 8)
    }

    /** An image part as a data: URL, or null (missing, not an image, or over the budget). */
    public String imageDataUrl(String path) throws IOException {
        if (path == null) {
            return null;
        }
        String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String mime;
        switch (ext) {
            case "png": mime = "image/png"; break;
            case "jpg": case "jpeg": mime = "image/jpeg"; break;
            case "gif": mime = "image/gif"; break;
            case "bmp": mime = "image/bmp"; break;
            case "webp": mime = "image/webp"; break;
            case "svg": mime = "image/svg+xml"; break;
            default: return null; // emf, wmf and others: browsers cannot show them
        }
        ZipEntry e = mZip.getEntry(path);
        if (e == null || mImageBytes + Math.max(0, e.getSize()) > MAX_IMAGES) {
            return null;
        }
        byte[] b = bytes(path);
        mImageBytes += b.length;
        return "data:" + mime + ";base64," + base64(b);
    }

    // ---- DOM helpers -------------------------------------------------------------------------

    public static List<Element> children(Element e, String local) {
        List<Element> out = new ArrayList<>();
        if (e == null) {
            return out;
        }
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && (local == null || local.equals(n.getLocalName()))) {
                out.add((Element) n);
            }
        }
        return out;
    }

    public static Element child(Element e, String local) {
        if (e == null) {
            return null;
        }
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && local.equals(n.getLocalName())) {
                return (Element) n;
            }
        }
        return null;
    }

    /** The element at a path of local names below {@code e}, e.g. path(sp, "spPr", "xfrm"). */
    public static Element path(Element e, String... locals) {
        for (String l : locals) {
            e = child(e, l);
            if (e == null) {
                return null;
            }
        }
        return e;
    }

    public static List<Element> all(Element e, String local) {
        List<Element> out = new ArrayList<>();
        if (e == null) {
            return out;
        }
        NodeList list = e.getElementsByTagNameNS("*", local);
        for (int i = 0; i < list.getLength(); i++) {
            out.add((Element) list.item(i));
        }
        return out;
    }

    /** An attribute by local name, whatever its prefix (w:val, r:id, val). Empty when absent. */
    public static String attr(Element e, String local) {
        if (e == null) {
            return "";
        }
        NamedNodeMap attrs = e.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            String name = a.getLocalName() != null ? a.getLocalName() : a.getName();
            if (local.equals(name)) {
                return a.getValue();
            }
        }
        return "";
    }

    /** A relationship id (r:id), told apart from other "id" attributes by its namespace. */
    public static String relId(Element e) {
        if (e == null) {
            return "";
        }
        NamedNodeMap attrs = e.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            String ns = a.getNamespaceURI();
            if ("id".equals(a.getLocalName()) && ns != null && ns.endsWith("/relationships")) {
                return a.getValue();
            }
        }
        return attr(e, "id");
    }

    public static long longAttr(Element e, String local, long fallback) {
        try {
            return Long.parseLong(attr(e, local));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** Whether an on/off property (w:b, a b="1") is on. */
    public static boolean on(Element prop) {
        if (prop == null) {
            return false;
        }
        String v = attr(prop, "val");
        return v.isEmpty() || v.equals("1") || v.equals("true") || v.equals("on");
    }

    public static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '&': sb.append("&amp;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&#39;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    /** A color attribute (RRGGBB) as CSS, or null when it is not a plain hex color. */
    public static String hexColor(String v) {
        return v != null && v.matches("[0-9A-Fa-f]{6}") ? "#" + v : null;
    }

    /** Only http(s) and mailto links are kept. */
    public static String safeUrl(String url) {
        if (url == null) {
            return null;
        }
        String l = url.trim().toLowerCase(Locale.ROOT);
        return l.startsWith("http://") || l.startsWith("https://") || l.startsWith("mailto:") ? url.trim() : null;
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    public static String base64(byte[] b) {
        StringBuilder sb = new StringBuilder((b.length + 2) / 3 * 4);
        for (int i = 0; i < b.length; i += 3) {
            int n = (b[i] & 0xff) << 16 | (i + 1 < b.length ? (b[i + 1] & 0xff) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 0xff : 0);
            sb.append(B64[n >> 18 & 63]).append(B64[n >> 12 & 63])
                    .append(i + 1 < b.length ? B64[n >> 6 & 63] : '=').append(i + 2 < b.length ? B64[n & 63] : '=');
        }
        return sb.toString();
    }
}
