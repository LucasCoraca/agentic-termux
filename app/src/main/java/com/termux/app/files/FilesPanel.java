package com.termux.app.files;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.text.style.BackgroundColorSpan;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.AgentPrefs;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The file browser of the agent screen: the folders and files of the conversation's working
 * directory, and a preview of the file tapped (text and code with line numbers, Markdown,
 * images, PDFs). The agent's replies open files here when the user taps their paths.
 */
public final class FilesPanel extends LinearLayout {

    public interface Host {
        void onClose();

        /** Show a web page or HTML file in the agent browser. */
        void onOpenInBrowser(File file);

        /** Renders Markdown the way the chat does. */
        void renderMarkdown(TextView view, String markdown, File baseDir);

        /** Long press: put a reference to the file in the message being written. */
        void onMention(String path);
    }

    private static final int MAX_TEXT_BYTES = 512 * 1024;
    private static final int MAX_LINES = 5000;
    private static final int MAX_ENTRIES = 3000;
    private static final int MAX_IMAGE_SIDE = 2048;
    private static final Set<String> IMAGES = new HashSet<>(Arrays.asList(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "ico"));
    private static final Set<String> MARKDOWN = new HashSet<>(Arrays.asList("md", "markdown", "mdx"));
    private static final Set<String> OLD_OFFICE = new HashSet<>(Arrays.asList("doc", "xls", "ppt", "pps", "dot", "xlt", "pot"));
    private static final Set<String> WEB = new HashSet<>(Arrays.asList("html", "htm", "xhtml", "svg"));

    private final Host mHost;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mLoader = Executors.newSingleThreadExecutor();
    private final Typeface mMono;
    private final TextView mTitle;
    private final TextView mSubtitle;
    private final ImageButton mBack;
    private final ImageButton mSource;
    private final ImageButton mBrowser;
    private final ImageButton mOpenWith;
    private final ImageButton mRefresh;
    private final ListView mList;
    private final TextView mEmpty;
    private final FrameLayout mPreview;
    private final EntryAdapter mAdapter = new EntryAdapter();

    private File mRoot;
    private File mDir;
    private File mFile;
    private int mLine;
    private boolean mShowSource;
    /** The file opened from outside; back from its preview leaves the browser. */
    private File mReturnFile;
    /** Bumped on every navigation; late background results for older ones are dropped. */
    private int mListGeneration;
    private int mGeneration;
    private PdfPages mPdf;
    /** The page of a Word, Excel or PowerPoint preview. */
    private android.webkit.WebView mWeb;

    public FilesPanel(Context context, Host host, Typeface mono) {
        super(context);
        mHost = host;
        mMono = mono != null ? mono : Typeface.MONOSPACE;
        setOrientation(VERTICAL);
        setBackgroundColor(color(R.color.agent_background));

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(56));
        bar.setPadding(dp(4), 0, dp(4), 0);
        mBack = iconButton(R.drawable.ic_oc_back, R.string.agent_files_back, v -> {
            if (!back()) {
                mHost.onClose();
            }
        });
        bar.addView(mBack);
        LinearLayout titles = new LinearLayout(context);
        titles.setOrientation(VERTICAL);
        titles.setPadding(dp(8), 0, dp(4), 0);
        mTitle = new TextView(context);
        mTitle.setTextSize(16);
        mTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mTitle.setTextColor(color(R.color.agent_text));
        mTitle.setSingleLine(true);
        mTitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        titles.addView(mTitle);
        mSubtitle = new TextView(context);
        mSubtitle.setTextSize(12);
        mSubtitle.setTextColor(color(R.color.agent_text_secondary));
        mSubtitle.setSingleLine(true);
        mSubtitle.setEllipsize(TextUtils.TruncateAt.START);
        titles.addView(mSubtitle);
        bar.addView(titles, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        mSource = iconButton(R.drawable.ic_oc_code, R.string.agent_files_source, v -> {
            mShowSource = !mShowSource;
            mLine = 0;
            showPreview();
        });
        bar.addView(mSource);
        mBrowser = iconButton(R.drawable.ic_oc_tool_web, R.string.agent_files_open_browser, v -> {
            if (mFile != null) {
                mHost.onOpenInBrowser(mFile);
            }
        });
        bar.addView(mBrowser);
        mOpenWith = iconButton(R.drawable.ic_oc_open_external, R.string.agent_files_open_with, v -> openWith());
        bar.addView(mOpenWith);
        mRefresh = iconButton(R.drawable.ic_oc_refresh, R.string.agent_files_refresh, v -> refresh());
        bar.addView(mRefresh);
        bar.addView(iconButton(R.drawable.ic_oc_close, R.string.agent_files_close, v -> mHost.onClose()));
        addView(bar, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View line = new View(context);
        line.setBackgroundColor(color(R.color.agent_border));
        addView(line, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));

        FrameLayout content = new FrameLayout(context);
        mList = new ListView(context);
        mList.setDivider(null);
        mList.setAdapter(mAdapter);
        mList.setOnItemClickListener((parent, view, position, id) -> {
            Entry e = mAdapter.getItem(position);
            if (e.dir) {
                showDir(e.file);
            } else {
                openFile(e.file, 0);
            }
        });
        mList.setOnItemLongClickListener((parent, view, position, id) -> {
            mHost.onMention(mention(mAdapter.getItem(position).file));
            return true;
        });
        content.addView(mList, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mEmpty = new TextView(context);
        mEmpty.setTextSize(14);
        mEmpty.setTextColor(color(R.color.agent_text_secondary));
        mEmpty.setGravity(Gravity.CENTER);
        mEmpty.setPadding(dp(24), dp(24), dp(24), dp(24));
        mEmpty.setVisibility(GONE);
        content.addView(mEmpty, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mPreview = new FrameLayout(context);
        mPreview.setVisibility(GONE);
        content.addView(mPreview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addView(content, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    // ---- Navigation -----------------------------------------------------------------------

    /** The conversation's working directory; changing it starts over there. */
    public void setRoot(String root) {
        File r = FileLinks.normalize(new File(root));
        if (!r.equals(mRoot)) {
            mRoot = r;
            closePreviewQuietly();
            mDir = r;
        }
    }

    /** Shows the current folder or file again, reading it from disk. */
    public void refresh() {
        if (mFile != null) {
            showPreview();
        } else {
            showDir(mDir != null ? mDir : mRoot);
        }
    }

    public void showDir(File dir) {
        closePreviewQuietly();
        mDir = dir;
        int generation = ++mListGeneration;
        updateBar();
        mList.setVisibility(VISIBLE);
        mEmpty.setVisibility(GONE);
        mLoader.execute(() -> {
            List<Entry> entries = list(dir);
            mMain.post(() -> {
                if (generation != mListGeneration) {
                    return;
                }
                mAdapter.set(entries == null ? Collections.emptyList() : entries);
                mList.setSelection(0);
                if (mFile == null) {
                    com.termux.app.activities.AgentMotion.reveal(mList); // The folder's entries settle in.
                }
                if (mFile == null && (entries == null || entries.isEmpty())) {
                    mEmpty.setText(entries == null ? R.string.agent_files_unreadable : R.string.agent_files_empty);
                    mEmpty.setVisibility(VISIBLE);
                }
            });
        });
    }

    /**
     * Previews a file opened from outside the browser (a link or miniature in the chat): back
     * from it closes the browser instead of showing its folder.
     */
    public void openFileFromOutside(File file, int line) {
        openFile(file, line);
        mReturnFile = file.isDirectory() ? null : file;
    }

    /** Previews {@code file} (a folder is listed), scrolled to {@code line} when above 0. */
    public void openFile(File file, int line) {
        mReturnFile = null;
        if (file.isDirectory()) {
            showDir(file);
            return;
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.equals(mDir)) {
            showDir(parent);
        }
        mFile = file;
        mLine = line;
        mShowSource = line > 0;
        showPreview();
    }

    /** Back: leaves the preview, then goes up to the working directory. False when at the top. */
    public boolean back() {
        if (mFile != null && mFile.equals(mReturnFile)) {
            mReturnFile = null;
            closePreviewQuietly();
            mList.setVisibility(VISIBLE);
            mEmpty.setVisibility(mAdapter.getCount() == 0 ? VISIBLE : GONE);
            updateBar();
            return false;
        }
        if (mFile != null) {
            closePreviewQuietly();
            mGeneration++;
            mList.setVisibility(VISIBLE);
            com.termux.app.activities.AgentMotion.reveal(mList);
            mEmpty.setVisibility(mAdapter.getCount() == 0 ? VISIBLE : GONE);
            updateBar();
            return true;
        }
        if (mDir != null && mRoot != null && !mDir.equals(mRoot)) {
            File parent = FileLinks.isInside(mDir, mRoot) ? mDir.getParentFile() : mRoot;
            showDir(parent != null ? parent : mRoot);
            return true;
        }
        return false;
    }

    private void closePreviewQuietly() {
        mFile = null;
        mLine = 0;
        releaseWeb();
        mPreview.removeAllViews();
        mPreview.setVisibility(GONE);
        closePdf();
    }

    private void updateBar() {
        boolean preview = mFile != null;
        File shown = preview ? mFile : mDir;
        if (shown == null) {
            return;
        }
        boolean atRoot = !preview && shown.equals(mRoot);
        mBack.setVisibility(preview || !atRoot ? VISIBLE : INVISIBLE);
        String display = AgentPrefs.displayPath(getContext(), shown.getAbsolutePath());
        mTitle.setText(shown.getName().isEmpty() || display.equals("~") ? display : shown.getName());
        mSubtitle.setText(preview
                ? display + " · " + Formatter.formatShortFileSize(getContext(), shown.length())
                : atRoot ? getContext().getString(R.string.agent_files_working_folder, display) : display);
        String ext = preview ? extension(mFile) : "";
        mSource.setVisibility(preview && MARKDOWN.contains(ext) ? VISIBLE : GONE);
        mSource.setImageTintList(android.content.res.ColorStateList.valueOf(
                color(mShowSource ? R.color.agent_series_1 : R.color.agent_text)));
        mBrowser.setVisibility(preview && WEB.contains(ext) ? VISIBLE : GONE);
        mOpenWith.setVisibility(preview ? VISIBLE : GONE);
        mRefresh.setVisibility(VISIBLE);
    }

    // ---- Listing ---------------------------------------------------------------------------

    private static final class Entry {
        final File file;
        final boolean dir;
        final long size;
        final long modified;
        final int children;

        Entry(File file, boolean dir, long size, long modified, int children) {
            this.file = file;
            this.dir = dir;
            this.size = size;
            this.modified = modified;
            this.children = children;
        }
    }

    /** Folders first, then files, by name; null when the folder cannot be read. */
    private static List<Entry> list(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return null;
        }
        List<Entry> out = new ArrayList<>();
        boolean count = files.length <= 300;
        for (File f : files) {
            if (out.size() >= MAX_ENTRIES) {
                break;
            }
            boolean d = f.isDirectory();
            int children = -1;
            if (d && count) {
                String[] names = f.list();
                children = names == null ? -1 : names.length;
            }
            out.add(new Entry(f, d, d ? 0 : f.length(), f.lastModified(), children));
        }
        Collections.sort(out, (a, b) -> {
            if (a.dir != b.dir) {
                return a.dir ? -1 : 1;
            }
            boolean ah = a.file.getName().startsWith("."), bh = b.file.getName().startsWith(".");
            if (ah != bh) {
                return ah ? 1 : -1;
            }
            return a.file.getName().compareToIgnoreCase(b.file.getName());
        });
        return out;
    }

    private final class EntryAdapter extends BaseAdapter {
        private List<Entry> mEntries = Collections.emptyList();

        void set(List<Entry> entries) {
            mEntries = entries;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return mEntries.size();
        }

        @Override
        public Entry getItem(int position) {
            return mEntries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = convertView instanceof Row ? (Row) convertView : new Row(getContext());
            row.bind(getItem(position));
            return row;
        }
    }

    private final class Row extends LinearLayout {
        final ImageView icon;
        final TextView name;
        final TextView meta;

        Row(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(16), dp(10), dp(16), dp(10));
            setMinimumHeight(dp(56));
            TypedArray a = context.obtainStyledAttributes(new int[]{android.R.attr.selectableItemBackground});
            setBackground(a.getDrawable(0));
            a.recycle();
            icon = new ImageView(context);
            addView(icon, new LayoutParams(dp(24), dp(24)));
            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(VERTICAL);
            texts.setPadding(dp(16), 0, 0, 0);
            name = new TextView(context);
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(name);
            meta = new TextView(context);
            meta.setTextSize(12);
            meta.setTextColor(color(R.color.agent_text_tertiary));
            meta.setSingleLine(true);
            texts.addView(meta);
            addView(texts, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }

        void bind(Entry e) {
            icon.setImageResource(e.dir ? R.drawable.ic_oc_folder : R.drawable.ic_oc_file);
            icon.setImageTintList(android.content.res.ColorStateList.valueOf(
                    color(e.dir ? R.color.agent_series_1 : R.color.agent_text_secondary)));
            name.setText(e.file.getName());
            name.setTextColor(color(e.file.getName().startsWith(".") ? R.color.agent_text_secondary : R.color.agent_text));
            String when = e.modified > 0 ? DateUtils.getRelativeTimeSpanString(e.modified, System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString() : "";
            String what = e.dir ? (e.children >= 0 ? getResources().getQuantityString(R.plurals.agent_files_items, e.children, e.children) : "")
                    : Formatter.formatShortFileSize(getContext(), e.size);
            meta.setText(what.isEmpty() ? when : when.isEmpty() ? what : what + " · " + when);
        }
    }

    // ---- Preview ---------------------------------------------------------------------------

    private void showPreview() {
        File file = mFile;
        if (file == null) {
            return;
        }
        int generation = ++mGeneration;
        closePdf();
        releaseWeb();
        mPreview.removeAllViews();
        boolean wasPreview = mPreview.getVisibility() == VISIBLE;
        mPreview.setVisibility(VISIBLE);
        if (!wasPreview) {
            com.termux.app.activities.AgentMotion.reveal(mPreview);
        }
        mList.setVisibility(GONE);
        mEmpty.setVisibility(GONE);
        updateBar();
        String ext = extension(file);
        if (!file.isFile()) {
            showMessage(getContext().getString(R.string.agent_files_not_found, file.getAbsolutePath()));
            return;
        }
        int width = Math.max(getWidth(), dp(320));
        mLoader.execute(() -> {
            Runnable show;
            try {
                if (IMAGES.contains(ext)) {
                    Drawable image = loadImage(file);
                    show = image == null ? () -> showBinary(file) : () -> showImage(image);
                } else if (com.termux.app.files.office.OfficeHtml.supports(ext)) {
                    String html = com.termux.app.files.office.OfficeHtml.render(file, ext);
                    show = () -> showHtml(html);
                } else if (OLD_OFFICE.contains(ext)) {
                    show = () -> showMessage(getContext().getString(R.string.agent_files_old_office));
                } else if (ext.equals("pdf")) {
                    PdfPages pdf = PdfPages.open(file, Math.min(width, 1440));
                    show = () -> showPdf(pdf, generation);
                } else {
                    Text text = readText(file);
                    if (text == null) {
                        show = () -> showBinary(file);
                    } else if (MARKDOWN.contains(ext) && !mShowSource) {
                        show = () -> showMarkdown(text);
                    } else {
                        show = () -> showText(text);
                    }
                }
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                String message = getContext().getString(R.string.agent_files_read_failed,
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                show = () -> showMessage(message);
            }
            Runnable finalShow = show;
            mMain.post(() -> {
                if (generation == mGeneration && file.equals(mFile)) {
                    finalShow.run();
                }
            });
        });
    }

    private static final class Text {
        final String content;
        final int lines;
        final boolean cut;

        Text(String content, int lines, boolean cut) {
            this.content = content;
            this.lines = lines;
            this.cut = cut;
        }
    }

    /** The file as text, or null when it looks binary (a NUL byte near the start). */
    private static Text readText(File file) throws IOException {
        byte[] buf = new byte[(int) Math.min(file.length(), MAX_TEXT_BYTES)];
        int n = 0;
        try (InputStream in = new FileInputStream(file)) {
            for (int r; n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0; ) {
                n += r;
            }
        }
        for (int i = 0; i < Math.min(n, 8000); i++) {
            if (buf[i] == 0) {
                return null;
            }
        }
        String s = new String(buf, 0, n, StandardCharsets.UTF_8);
        boolean cut = file.length() > n;
        int lines = 1, end = s.length();
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                if (lines == MAX_LINES) {
                    end = i;
                    cut = true;
                    break;
                }
                lines++;
            }
        }
        if (cut && end == s.length()) {
            // Do not end in the middle of a line.
            int last = s.lastIndexOf('\n');
            if (last > 0) {
                end = last;
                lines--;
            }
        }
        String content = s.substring(0, end);
        if (content.endsWith("\n")) {
            content = content.substring(0, content.length() - 1);
            lines--;
        }
        return new Text(content.replace("\r\n", "\n").replace("\t", "    "), Math.max(1, lines), cut);
    }

    private void showText(Text text) {
        ScrollView scroll = new ScrollView(getContext());
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(VERTICAL);
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);

        StringBuilder numbers = new StringBuilder();
        for (int i = 1; i <= text.lines; i++) {
            numbers.append(i);
            if (i < text.lines) {
                numbers.append('\n');
            }
        }
        TextView gutter = codeView();
        gutter.setText(numbers);
        gutter.setGravity(Gravity.END);
        gutter.setTextColor(color(R.color.agent_text_tertiary));
        gutter.setPadding(dp(12), dp(12), dp(8), dp(12));
        gutter.setBackgroundColor(color(R.color.agent_canvas_weak));
        row.addView(gutter, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        HorizontalScrollView horizontal = new HorizontalScrollView(getContext());
        horizontal.setFillViewport(true);
        TextView code = codeView();
        code.setPadding(dp(12), dp(12), dp(16), dp(12));
        code.setTextIsSelectable(true);
        int line = mLine;
        if (line > 0 && line <= text.lines) {
            SpannableString s = new SpannableString(text.content);
            int start = 0;
            for (int i = 1; i < line; i++) {
                start = text.content.indexOf('\n', start) + 1;
            }
            int end = text.content.indexOf('\n', start);
            s.setSpan(new BackgroundColorSpan(androidx.core.graphics.ColorUtils.setAlphaComponent(color(R.color.agent_selection), 0x38)), start, end < 0 ? s.length() : end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            code.setText(s);
        } else {
            code.setText(text.content);
        }
        horizontal.addView(code, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(horizontal, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        column.addView(row);
        if (text.cut) {
            TextView note = new TextView(getContext());
            note.setTextSize(12);
            note.setTextColor(color(R.color.agent_text_secondary));
            note.setPadding(dp(16), dp(8), dp(16), dp(16));
            note.setText(getContext().getString(R.string.agent_files_truncated, text.lines));
            column.addView(note);
        }
        scroll.addView(column);
        mPreview.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (line > 0) {
            code.post(() -> {
                android.text.Layout layout = code.getLayout();
                if (layout != null && line - 1 < layout.getLineCount()) {
                    int y = code.getTotalPaddingTop() + layout.getLineTop(line - 1);
                    scroll.scrollTo(0, Math.max(0, y - scroll.getHeight() / 3));
                }
            });
        }
    }

    private TextView codeView() {
        TextView t = new TextView(getContext());
        t.setTypeface(mMono);
        t.setTextSize(12);
        t.setTextColor(color(R.color.agent_text));
        t.setLineSpacing(0, 1.15f);
        t.setHorizontallyScrolling(true);
        t.setIncludeFontPadding(false);
        return t;
    }

    private void showMarkdown(Text text) {
        ScrollView scroll = new ScrollView(getContext());
        TextView view = new TextView(getContext());
        view.setTextSize(15);
        view.setTextColor(color(R.color.agent_body_text));
        view.setLineSpacing(0, 1.3f);
        view.setPadding(dp(20), dp(16), dp(20), dp(32));
        view.setTextIsSelectable(true);
        mHost.renderMarkdown(view, text.content, mFile.getParentFile());
        scroll.addView(view);
        mPreview.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private Drawable loadImage(File file) throws IOException {
        if (Build.VERSION.SDK_INT >= 28) {
            // Also animates GIF and WebP, and reads HEIF.
            Drawable d = android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(file),
                    (decoder, info, source) -> {
                        int side = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                        int sample = 1;
                        while (side / sample > MAX_IMAGE_SIDE) sample *= 2;
                        decoder.setTargetSampleSize(sample);
                    });
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) {
                ((android.graphics.drawable.AnimatedImageDrawable) d).start();
            }
            return d;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), o);
        if (o.outWidth <= 0) {
            return null;
        }
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > MAX_IMAGE_SIDE) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(file.getAbsolutePath(), o);
        return b == null ? null : new android.graphics.drawable.BitmapDrawable(getResources(), b);
    }

    private void showImage(Drawable image) {
        ImageView view = new ImageView(getContext());
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setImageDrawable(image);
        view.setBackgroundColor(color(R.color.agent_canvas_weak));
        int p = dp(12);
        view.setPadding(p, p, p, p);
        mPreview.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mSubtitle.setText(mSubtitle.getText() + " · " + image.getIntrinsicWidth() + "×" + image.getIntrinsicHeight());
    }

    private void showBinary(File file) {
        String type = mimeType(file);
        showMessage(getContext().getString(R.string.agent_files_binary,
                (type != null ? type + ", " : "") + Formatter.formatShortFileSize(getContext(), file.length())));
    }

    private void showMessage(String message) {
        mPreview.removeAllViews();
        TextView t = new TextView(getContext());
        t.setTextSize(14);
        t.setTextColor(color(R.color.agent_text_secondary));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(24), dp(24), dp(24), dp(24));
        t.setText(message);
        mPreview.addView(t, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    // ---- Office ----------------------------------------------------------------------------

    /**
     * Shows a page made from a document. Its script only switches sheets and scales slides; the
     * document's text is escaped. No files or network: images are inline, links open outside.
     */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private void showHtml(String html) {
        android.webkit.WebView web = new android.webkit.WebView(getContext());
        // The page's own grey while the first WebView starts (it can take a few seconds).
        web.setBackgroundColor(0xFFECECEC);
        android.webkit.WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBlockNetworkLoads(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportZoom(true);
        web.setWebViewClient(new android.webkit.WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(android.webkit.WebView view, android.webkit.WebResourceRequest request) {
                try {
                    getContext().startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                } catch (ActivityNotFoundException ignored) {
                    // Nothing opens it.
                }
                return true;
            }
        });
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
        mWeb = web;
        mPreview.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void releaseWeb() {
        if (mWeb != null) {
            mPreview.removeView(mWeb);
            mWeb.destroy();
            mWeb = null;
        }
    }

    // ---- PDF -------------------------------------------------------------------------------

    /** A PDF's pages, drawn on the loader thread when they scroll into view. */
    private static final class PdfPages {
        final ParcelFileDescriptor fd;
        final android.graphics.pdf.PdfRenderer renderer;
        final int width;
        final int[] heights;
        final LruCache<Integer, Bitmap> cache = new LruCache<>(6);

        PdfPages(ParcelFileDescriptor fd, android.graphics.pdf.PdfRenderer renderer, int width, int[] heights) {
            this.fd = fd;
            this.renderer = renderer;
            this.width = width;
            this.heights = heights;
        }

        static PdfPages open(File file, int width) throws IOException {
            ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            android.graphics.pdf.PdfRenderer r;
            try {
                r = new android.graphics.pdf.PdfRenderer(fd);
            } catch (IOException | RuntimeException e) {
                fd.close();
                throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
            }
            int[] heights = new int[r.getPageCount()];
            for (int i = 0; i < heights.length; i++) {
                android.graphics.pdf.PdfRenderer.Page p = r.openPage(i);
                heights[i] = Math.max(1, Math.round(width * (float) p.getHeight() / Math.max(1, p.getWidth())));
                p.close();
            }
            return new PdfPages(fd, r, width, heights);
        }

        Bitmap render(int index) {
            Bitmap b = Bitmap.createBitmap(width, heights[index], Bitmap.Config.ARGB_8888);
            b.eraseColor(Color.WHITE);
            android.graphics.pdf.PdfRenderer.Page p = renderer.openPage(index);
            p.render(b, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            p.close();
            return b;
        }

        void close() {
            try {
                renderer.close();
                fd.close();
            } catch (IOException | RuntimeException ignored) {
            }
        }
    }

    private void showPdf(PdfPages pdf, int generation) {
        mPdf = pdf;
        mSubtitle.setText(mSubtitle.getText() + " · " + getResources().getQuantityString(R.plurals.agent_files_pages,
                pdf.heights.length, pdf.heights.length));
        ListView pages = new ListView(getContext());
        pages.setDivider(null);
        pages.setBackgroundColor(color(R.color.agent_canvas_weak));
        pages.setAdapter(new BaseAdapter() {
            @Override
            public int getCount() {
                return pdf.heights.length;
            }

            @Override
            public Object getItem(int position) {
                return position;
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                ImageView page = convertView instanceof ImageView ? (ImageView) convertView : new ImageView(getContext());
                page.setAdjustViewBounds(false);
                page.setScaleType(ImageView.ScaleType.FIT_CENTER);
                int w = parent.getWidth() - dp(16);
                int h = Math.round(w * (float) pdf.heights[position] / pdf.width);
                page.setLayoutParams(new ListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h + dp(8)));
                page.setPadding(dp(8), dp(4), dp(8), dp(4));
                page.setTag(position);
                Bitmap cached = pdf.cache.get(position);
                page.setImageBitmap(cached);
                if (cached == null) {
                    mLoader.execute(() -> {
                        if (mPdf != pdf) {
                            return;
                        }
                        Bitmap b;
                        try {
                            b = pdf.render(position);
                        } catch (RuntimeException | OutOfMemoryError e) {
                            return;
                        }
                        pdf.cache.put(position, b);
                        mMain.post(() -> {
                            if (generation == mGeneration && Integer.valueOf(position).equals(page.getTag())) {
                                page.setImageBitmap(b);
                            }
                        });
                    });
                }
                return page;
            }
        });
        mPreview.addView(pages, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void closePdf() {
        PdfPages pdf = mPdf;
        mPdf = null;
        if (pdf != null) {
            // On the loader thread, after any page it is drawing.
            mLoader.execute(pdf::close);
        }
    }

    // ---- Other apps --------------------------------------------------------------------------

    private void openWith() {
        File file = mFile;
        if (file == null) {
            return;
        }
        try {
            Uri uri = androidx.core.content.FileProvider.getUriForFile(getContext(),
                    getContext().getPackageName() + ".agent.files", file);
            String type = mimeType(file);
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, type != null ? type : "*/*");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(Intent.createChooser(view, file.getName()));
        } catch (IllegalArgumentException | ActivityNotFoundException e) {
            Toast.makeText(getContext(), R.string.agent_files_no_app, Toast.LENGTH_SHORT).show();
        }
    }

    private static String mimeType(File file) {
        String ext = extension(file);
        String type = ext.isEmpty() ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (type == null && (MARKDOWN.contains(ext) || ext.equals("txt") || ext.equals("log"))) {
            type = "text/plain";
        }
        return type;
    }

    /** How the agent should see the file: relative to the working directory when inside it. */
    private String mention(File file) {
        return mRoot != null && FileLinks.isInside(file, mRoot) ? FileLinks.relative(file, mRoot) : file.getAbsolutePath();
    }

    static String extension(File file) {
        String n = file.getName();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    // ---- Helpers -----------------------------------------------------------------------------

    private ImageButton iconButton(int icon, int description, View.OnClickListener click) {
        ImageButton b = new ImageButton(getContext());
        b.setImageResource(icon);
        b.setBackgroundResource(R.drawable.agent_bg_icon_button);
        b.setContentDescription(getContext().getString(description));
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int p = dp(12);
        b.setPadding(p, p, p, p);
        b.setOnClickListener(click);
        b.setLayoutParams(new LayoutParams(dp(48), dp(48)));
        return b;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private int color(int res) {
        return ContextCompat.getColor(getContext(), res);
    }
}
