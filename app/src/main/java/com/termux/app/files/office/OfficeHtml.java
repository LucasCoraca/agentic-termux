package com.termux.app.files.office;

import com.termux.agent.core.office.Ooxml;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipException;

/**
 * Word, Excel and PowerPoint files (the Office Open XML formats) as one HTML page for the file
 * browser's preview. Read directly from the zip, without any Office library.
 */
public final class OfficeHtml {

    private static final Set<String> WORD = new HashSet<>(Arrays.asList("docx", "docm", "dotx", "dotm"));
    private static final Set<String> EXCEL = new HashSet<>(Arrays.asList("xlsx", "xlsm", "xltx", "xltm"));
    private static final Set<String> POWERPOINT = new HashSet<>(Arrays.asList("pptx", "pptm", "ppsx", "ppsm", "potx", "potm"));

    private OfficeHtml() {
    }

    public static boolean supports(String extension) {
        String e = extension.toLowerCase(Locale.ROOT);
        return WORD.contains(e) || EXCEL.contains(e) || POWERPOINT.contains(e);
    }

    public static String render(File file, String extension) throws IOException {
        String e = extension.toLowerCase(Locale.ROOT);
        try (Ooxml pkg = new Ooxml(file)) {
            if (WORD.contains(e)) return Docx.render(pkg);
            if (EXCEL.contains(e)) return Xlsx.render(pkg);
            if (POWERPOINT.contains(e)) return Pptx.render(pkg);
            throw new IOException("unsupported file");
        } catch (ZipException ex) {
            // Old binary files renamed, or damaged ones.
            throw new IOException("not an Office Open XML file (old .doc/.xls/.ppt files cannot be previewed)", ex);
        }
    }

    private static final String CSS = ""
            + "*{box-sizing:border-box}"
            + "body{margin:0;background:#ececec;color:#1f1f1f;font:15px/1.5 -apple-system,Roboto,'Segoe UI',sans-serif;"
            + "-webkit-text-size-adjust:none}"
            + "a{color:#2a5bd7}img{max-width:100%}"
            + ".note{color:#666;font-size:13px;padding:8px 16px;margin:0}"
            + ".missing{color:#888;background:repeating-linear-gradient(45deg,#f3f3f3 0 8px,#e9e9e9 8px 16px);"
            + "display:flex;align-items:center;justify-content:center;font-size:12px}"
            // Word
            + ".paper{background:#fff;margin:12px;padding:28px 22px;box-shadow:0 1px 3px rgba(0,0,0,.15);overflow-wrap:anywhere}"
            + ".paper h1{font-size:1.6em;margin:.6em 0 .4em}.paper h2{font-size:1.35em;margin:.8em 0 .3em}"
            + ".paper h3{font-size:1.15em;margin:.8em 0 .3em}.paper h4,.paper h5,.paper h6{font-size:1em;margin:.8em 0 .3em}"
            + ".paper p{margin:0 0 .6em}.li{margin-bottom:.25em;text-indent:-1.2em;padding-left:1.2em}"
            + ".marker{display:inline-block;min-width:1.2em;text-indent:0}"
            + ".paper table{border-collapse:collapse;margin:.4em 0 .8em;width:100%}"
            + ".paper td{border:1px solid #bbb;padding:4px 6px;vertical-align:top}.paper td p{margin:0}"
            // Excel
            + ".tabs{position:sticky;top:0;z-index:3;display:flex;gap:4px;overflow-x:auto;padding:6px 8px;background:#f7f7f7;"
            + "border-bottom:1px solid #ddd}"
            + ".tabs button{border:0;border-radius:14px;padding:5px 12px;background:transparent;font:inherit;font-size:13px;"
            + "color:#444;white-space:nowrap}.tabs button.on{background:#1f1f1f;color:#fff}"
            + ".grid{overflow:auto;background:#fff}"
            + ".grid table{border-collapse:collapse;font-size:13px;background:#fff}"
            + ".grid td,.grid th{border:1px solid #e1e1e1;padding:3px 6px;white-space:nowrap;max-width:320px;overflow:hidden;"
            + "text-overflow:ellipsis}"
            + ".grid th{background:#f4f4f4;color:#777;font-weight:normal;font-size:11px;text-align:center;position:sticky}"
            + ".grid thead th{top:0;z-index:1}.grid tbody th{left:0}.grid td.num{text-align:right}.grid td.b{font-weight:bold}"
            // PowerPoint
            + "body.pptx{padding:10px}"
            + ".wrap{position:relative;overflow:hidden;box-shadow:0 1px 4px rgba(0,0,0,.25);background:#fff}"
            + ".slide{position:absolute;left:0;top:0;transform-origin:0 0;overflow:hidden;font-family:Calibri,Carlito,Roboto,sans-serif}"
            + ".bg{position:absolute;inset:0}"
            + ".sh{position:absolute;overflow:visible}"
            + ".tx{position:absolute;inset:0;display:flex;flex-direction:column;line-height:1.15}"
            + ".tx p{margin:0 0 .12em;overflow-wrap:anywhere}.bu{display:inline-block}"
            + ".ptbl{width:100%;height:100%;border-collapse:collapse}.ptbl td{border:1px solid #fff;padding:4px 8px;"
            + "background:#e8ebf2;vertical-align:top}"
            + ".num{color:#777;font-size:12px;text-align:center;margin:4px 0 14px}";

    static String page(String kind, String body) {
        return "<!doctype html><html><head><meta charset=utf-8>"
                + "<meta name=viewport content=\"width=device-width,initial-scale=1\"><style>" + CSS + "</style></head>"
                + "<body class=" + kind + ">" + body + "</body></html>";
    }
}
