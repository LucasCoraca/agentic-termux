package com.termux.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.Base64;
import android.webkit.MimeTypeMap;

import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Files attached to a chat message. Each is copied into {@code ~/attachments/} so the agent's
 * tools can open it; images are also sent to vision models as downscaled JPEG data URLs. The
 * prompt carries an "[Attached files]" block listing the paths, which the chat UI strips and
 * shows as thumbnails/chips instead.
 */
public final class AgentAttachments {

    public static final String BLOCK_HEADER = "[Attached files]";
    private static final String BLOCK_MARKER = "\n\n" + BLOCK_HEADER + "\n";
    /** Longest image edge sent to the model; larger photos only cost tokens. */
    private static final int MAX_IMAGE_EDGE = 1568;

    public static final class Attachment {
        public final String path;
        public final String name;
        public final String mime;
        public final long size;

        public Attachment(String path, String name, String mime, long size) {
            this.path = path;
            this.name = name;
            this.mime = mime == null ? "application/octet-stream" : mime;
            this.size = size;
        }

        public boolean isImage() {
            return isImageMime(mime);
        }
    }

    /** Prompt text and attachment paths split back apart. */
    public static final class Parsed {
        public final String text;
        public final List<String> paths;

        Parsed(String text, List<String> paths) {
            this.text = text;
            this.paths = paths;
        }
    }

    private AgentAttachments() {
    }

    public static File dir() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "attachments");
    }

    /** Copies a picked/shared document into {@code ~/attachments/} (blocking). */
    public static Attachment importUri(Context context, Uri uri) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String name = null;
        long size = -1;
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int s = c.getColumnIndex(OpenableColumns.SIZE);
                if (n >= 0) {
                    name = c.getString(n);
                }
                if (s >= 0 && !c.isNull(s)) {
                    size = c.getLong(s);
                }
            }
        } catch (RuntimeException ignored) {
        }
        String mime = resolver.getType(uri);
        if (TextUtils.isEmpty(name)) {
            name = uri.getLastPathSegment() == null ? "file" : uri.getLastPathSegment();
        }
        mime = fixMime(mime, name);
        File target = newTarget(name, mime);
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) {
                throw new IOException("cannot open " + uri);
            }
            copy(in, target);
        }
        return new Attachment(target.getAbsolutePath(), target.getName(), mime, target.length());
    }

    /** Moves a camera capture into {@code ~/attachments/}. */
    public static Attachment importFile(File source, String displayName, String mime) throws IOException {
        File target = newTarget(displayName, mime);
        if (!source.renameTo(target)) {
            try (InputStream in = new FileInputStream(source)) {
                copy(in, target);
            }
            //noinspection ResultOfMethodCallIgnored
            source.delete();
        }
        return new Attachment(target.getAbsolutePath(), target.getName(), mime, target.length());
    }

    /** Existing file (from a saved conversation) as an attachment. */
    public static Attachment fromPath(String path) {
        File f = new File(path);
        return new Attachment(path, f.getName(), fixMime(null, f.getName()), f.length());
    }

    // ------------------------------------------------------------------ prompt block

    /** Appends the "[Attached files]" block to the typed text. */
    public static String withBlock(String text, List<Attachment> attachments) {
        if (attachments.isEmpty()) {
            return text;
        }
        StringBuilder b = new StringBuilder(text == null ? "" : text.trim());
        b.append(b.length() == 0 ? BLOCK_HEADER + "\n" : BLOCK_MARKER);
        for (Attachment a : attachments) {
            b.append("- ").append(a.path).append(" (").append(a.mime).append(", ").append(formatSize(a.size)).append(")\n");
        }
        b.append("The files are saved at these paths; open them with your tools when needed.");
        return b.toString();
    }

    /** Splits a prompt built by {@link #withBlock} back into the typed text and the paths. */
    public static Parsed parse(String prompt) {
        List<String> paths = new ArrayList<>();
        if (prompt == null) {
            return new Parsed("", paths);
        }
        int at;
        String text;
        if (prompt.startsWith(BLOCK_HEADER + "\n")) {
            at = BLOCK_HEADER.length() + 1;
            text = "";
        } else {
            int i = prompt.lastIndexOf(BLOCK_MARKER);
            if (i < 0) {
                return new Parsed(prompt, paths);
            }
            at = i + BLOCK_MARKER.length();
            text = prompt.substring(0, i);
        }
        for (String line : prompt.substring(at).split("\n")) {
            if (!line.startsWith("- ")) {
                continue;
            }
            int end = line.lastIndexOf(" (");
            paths.add(end > 2 ? line.substring(2, end) : line.substring(2));
        }
        return new Parsed(text, paths);
    }

    // ------------------------------------------------------------------ images

    public static boolean isImageMime(String mime) {
        return mime != null && mime.startsWith("image/") && !mime.equals("image/svg+xml");
    }

    public static boolean isImagePath(String path) {
        return isImageMime(fixMime(null, path));
    }

    /** Image file → {@code data:image/jpeg;base64,...}, rotated upright and at most 1568px. */
    public static String dataUrl(String path) throws IOException {
        Bitmap bitmap = decode(path, MAX_IMAGE_EDGE);
        if (bitmap == null) {
            throw new IOException("not a readable image: " + path);
        }
        if (bitmap.hasAlpha()) {
            // JPEG has no alpha: flatten transparent screenshots/stickers onto white.
            Bitmap flat = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(flat);
            canvas.drawColor(Color.WHITE);
            canvas.drawBitmap(bitmap, 0, 0, null);
            bitmap.recycle();
            bitmap = flat;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out);
        bitmap.recycle();
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    /** Decodes {@code path} with its longest edge at most {@code maxEdge}, upright. Null on failure. */
    public static Bitmap decode(String path, int maxEdge) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bitmap;
        try {
            bitmap = BitmapFactory.decodeFile(path, opts);
        } catch (OutOfMemoryError e) {
            return null;
        }
        if (bitmap == null) {
            return null;
        }
        Matrix m = new Matrix();
        int rotation = exifRotation(path);
        if (rotation != 0) {
            m.postRotate(rotation);
        }
        float scale = Math.min(1f, maxEdge / (float) Math.max(bitmap.getWidth(), bitmap.getHeight()));
        if (scale < 1f) {
            m.postScale(scale, scale);
        }
        if (m.isIdentity()) {
            return bitmap;
        }
        Bitmap out = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), m, true);
        if (out != bitmap) {
            bitmap.recycle();
        }
        return out;
    }

    private static int exifRotation(String path) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return 0;
        }
        try {
            android.media.ExifInterface exif = new android.media.ExifInterface(path);
            switch (exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                case android.media.ExifInterface.ORIENTATION_ROTATE_90:
                    return 90;
                case android.media.ExifInterface.ORIENTATION_ROTATE_180:
                    return 180;
                case android.media.ExifInterface.ORIENTATION_ROTATE_270:
                    return 270;
                default:
                    return 0;
            }
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ helpers

    public static String formatSize(long bytes) {
        if (bytes < 0) {
            return "?";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return Math.round(bytes / 1024.0) + " KB";
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    static String fixMime(String mime, String name) {
        if (!TextUtils.isEmpty(mime) && !"application/octet-stream".equals(mime)) {
            return mime;
        }
        int dot = name == null ? -1 : name.lastIndexOf('.');
        if (dot >= 0) {
            String fromExt = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (fromExt != null) {
                return fromExt;
            }
        }
        return TextUtils.isEmpty(mime) ? "application/octet-stream" : mime;
    }

    private static File newTarget(String name, String mime) throws IOException {
        File dir = dir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        // Safe for shells and for the prompt block: no spaces, slashes or parentheses.
        String clean = name.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^[._]+", "");
        if (clean.length() > 80) {
            clean = clean.substring(clean.length() - 80);
        }
        if (clean.isEmpty()) {
            clean = "file";
        }
        if (clean.indexOf('.') < 0) {
            String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            if (ext != null) {
                clean = clean + "." + ext;
            }
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File target = new File(dir, stamp + "-" + clean);
        for (int i = 2; target.exists(); i++) {
            target = new File(dir, stamp + "-" + i + "-" + clean);
        }
        return target;
    }

    private static void copy(InputStream in, File target) throws IOException {
        try (OutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            throw e;
        }
    }
}
