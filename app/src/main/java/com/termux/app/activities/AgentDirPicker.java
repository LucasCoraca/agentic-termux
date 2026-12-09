package com.termux.app.activities;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Environment;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.AgentPrefs;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Picks the folder the agent works in. A plain folder browser (not the system document picker)
 * because the shell needs a real path, not a content URI.
 */
public final class AgentDirPicker {

    public interface OnPicked {
        void onPicked(String path);
    }

    private final Activity mActivity;
    private final OnPicked mOnPicked;
    private final List<File> mChildren = new ArrayList<>();
    private File mDir;
    private boolean mUnreadable;
    private EditText mPath;
    private AlertDialog mDialog;

    private final BaseAdapter mAdapter = new BaseAdapter() {
        @Override
        public int getCount() {
            return 1 + (mUnreadable ? 1 : mChildren.size());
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
        public boolean isEnabled(int position) {
            return position == 0 ? mDir.getParentFile() != null : !mUnreadable;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            TextView view = convertView instanceof TextView ? (TextView) convertView : newRow();
            view.setBackgroundResource(R.drawable.agent_bg_row);
            if (position == 0) {
                view.setText(R.string.agent_workdir_up);
                view.setTextColor(color(mDir.getParentFile() != null ? R.color.agent_link : R.color.agent_text_tertiary));
            } else if (mUnreadable) {
                view.setText(isSharedStorage(mDir) ? R.string.agent_workdir_no_storage : R.string.agent_workdir_unreadable);
                view.setTextColor(color(R.color.agent_text_tertiary));
                view.setBackground(null);
            } else {
                view.setText(mChildren.get(position - 1).getName() + "/");
                view.setTextColor(color(R.color.agent_text));
            }
            return view;
        }
    };

    public static void show(Activity activity, String current, OnPicked onPicked) {
        new AgentDirPicker(activity, onPicked).open(new File(current));
    }

    private AgentDirPicker(Activity activity, OnPicked onPicked) {
        mActivity = activity;
        mOnPicked = onPicked;
    }

    private void open(File start) {
        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(4), dp(16), 0);

        LinearLayout shortcuts = new LinearLayout(mActivity);
        shortcuts.setOrientation(LinearLayout.HORIZONTAL);
        addShortcut(shortcuts, R.string.agent_workdir_home, new File(TermuxConstants.TERMUX_HOME_DIR_PATH));
        addShortcut(shortcuts, R.string.agent_workdir_storage, Environment.getExternalStorageDirectory());
        addShortcut(shortcuts, R.string.agent_workdir_termux, new File(TermuxConstants.TERMUX_FILES_DIR_PATH));
        HorizontalScrollView scroller = new HorizontalScrollView(mActivity);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.addView(shortcuts);
        box.addView(scroller);

        mPath = new EditText(mActivity);
        mPath.setSingleLine(true);
        mPath.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_URI);
        mPath.setImeOptions(EditorInfo.IME_ACTION_GO);
        mPath.setTypeface(Typeface.MONOSPACE);
        mPath.setBackgroundResource(R.drawable.agent_bg_input);
        mPath.setPadding(dp(14), dp(10), dp(14), dp(10));
        mPath.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mPath.setTextColor(color(R.color.agent_text));
        mPath.setOnEditorActionListener((v, actionId, event) -> {
            File typed = typedDir();
            if (typed != null && typed.isDirectory()) {
                navigate(typed);
            } else {
                mPath.setError(mActivity.getString(R.string.agent_workdir_not_found));
            }
            return true;
        });
        LinearLayout.LayoutParams pathParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pathParams.topMargin = dp(10);
        box.addView(mPath, pathParams);

        ListView list = new ListView(mActivity);
        list.setDivider(null);
        list.setSelector(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        list.setAdapter(mAdapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position == 0) {
                File up = mDir.getParentFile();
                if (up != null) {
                    navigate(up);
                }
            } else if (!mUnreadable) {
                navigate(mChildren.get(position - 1));
            }
        });
        int height = Math.round(mActivity.getResources().getDisplayMetrics().heightPixels * 0.42f);
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height);
        listParams.topMargin = dp(8);
        box.addView(list, listParams);

        mDialog = new AlertDialog.Builder(mActivity)
                .setTitle(R.string.agent_workdir_title)
                .setView(box)
                .setPositiveButton(R.string.agent_workdir_use, null)
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .setNeutralButton(R.string.agent_workdir_new_folder, null)
                .create();
        mDialog.show();
        // Set after show() so the dialog stays open when the choice is not valid.
        mDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> choose());
        mDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> promptNewFolder());

        File dir = start;
        while (dir != null && !dir.isDirectory()) {
            dir = dir.getParentFile();
        }
        navigate(dir != null ? dir : new File(TermuxConstants.TERMUX_HOME_DIR_PATH));
    }

    private void addShortcut(LinearLayout row, int label, File dir) {
        TextView chip = new TextView(mActivity);
        chip.setText(label);
        chip.setGravity(Gravity.CENTER);
        chip.setMaxLines(1);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        chip.setPadding(dp(12), dp(7), dp(12), dp(7));
        chip.setBackgroundResource(R.drawable.agent_bg_button_neutral);
        chip.setTextColor(color(R.color.agent_text));
        chip.setOnClickListener(v -> navigate(dir));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (row.getChildCount() > 0) {
            lp.leftMargin = dp(6);
        }
        row.addView(chip, lp);
    }

    private void navigate(File dir) {
        mDir = dir.getAbsoluteFile();
        mPath.setText(AgentPrefs.displayPath(mActivity, mDir.getPath()));
        mPath.setSelection(mPath.length());
        mPath.setError(null);
        mChildren.clear();
        File[] files = mDir.listFiles();
        mUnreadable = files == null;
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    mChildren.add(f);
                }
            }
            // Visible folders first, then hidden ones, each alphabetically.
            mChildren.sort((a, b) -> {
                boolean ha = a.getName().startsWith("."), hb = b.getName().startsWith(".");
                return ha != hb ? (ha ? 1 : -1) : a.getName().toLowerCase(Locale.ROOT).compareTo(b.getName().toLowerCase(Locale.ROOT));
            });
        }
        mAdapter.notifyDataSetChanged();
    }

    /** The folder typed in the path field ("~" means the Termux home); null if empty. */
    private File typedDir() {
        String text = mPath.getText().toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
        if (text.equals("~")) {
            text = home;
        } else if (text.startsWith("~/")) {
            text = home + text.substring(1);
        } else if (!text.startsWith("/")) {
            text = new File(mDir, text).getPath();
        }
        return new File(text).getAbsoluteFile();
    }

    private void choose() {
        File dir = typedDir();
        if (dir == null) {
            dir = mDir;
        }
        if (!dir.isDirectory()) {
            mPath.setError(mActivity.getString(R.string.agent_workdir_not_found));
            return;
        }
        String path;
        try {
            path = dir.getCanonicalPath();
        } catch (java.io.IOException e) {
            path = dir.getAbsolutePath();
        }
        mDialog.dismiss();
        mOnPicked.onPicked(path);
    }

    private void promptNewFolder() {
        EditText name = new EditText(mActivity);
        name.setSingleLine(true);
        name.setHint(R.string.agent_workdir_new_folder_hint);
        LinearLayout wrap = new LinearLayout(mActivity);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(mActivity)
                .setTitle(R.string.agent_workdir_new_folder)
                .setView(wrap)
                .setPositiveButton(R.string.agent_workdir_create, (d, w) -> {
                    String n = name.getText().toString().trim();
                    if (n.isEmpty() || n.contains("/") || n.equals(".") || n.equals("..")) {
                        return;
                    }
                    File created = new File(mDir, n);
                    if (created.isDirectory() || created.mkdirs()) {
                        navigate(created);
                    } else {
                        mPath.setError(mActivity.getString(R.string.agent_workdir_create_failed));
                    }
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private static boolean isSharedStorage(File dir) {
        String p = dir.getAbsolutePath();
        return p.startsWith("/storage") || p.startsWith("/sdcard");
    }

    private TextView newRow() {
        TextView view = new TextView(mActivity);
        view.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setPadding(dp(12), dp(11), dp(12), dp(11));
        view.setMinHeight(dp(44));
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        return view;
    }

    private int color(int res) {
        return ContextCompat.getColor(mActivity, res);
    }

    private int dp(int v) {
        return Math.round(v * mActivity.getResources().getDisplayMetrics().density);
    }
}
