package com.termux.app.activities;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.AgentProviders;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Model picker across all configured providers, with search. Shows cached model lists at once
 * and refreshes every provider in parallel; picking a model of another provider switches to it.
 */
public final class AgentModelPicker {

    public interface OnPicked {
        void onPicked();
    }

    private static final int STATE_LOADING = 0;
    private static final int STATE_OK = 1;
    private static final int STATE_EMPTY = 2;

    private static final class Row {
        final AgentProviders.Provider provider;
        final String model; // null: provider header
        final String custom; // non-null: "use typed name" row

        Row(AgentProviders.Provider provider, String model, String custom) {
            this.provider = provider;
            this.model = model;
            this.custom = custom;
        }
    }

    private final Activity mActivity;
    private final OnPicked mOnPicked;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final List<AgentProviders.Provider> mProviders = new ArrayList<>();
    private final Map<String, List<String>> mModels = new HashMap<>();
    private final Map<String, Integer> mStates = new HashMap<>();
    private final List<Row> mRows = new ArrayList<>();
    private final String mActiveId;
    private final String mCurrentModel;
    private String mQuery = "";
    private AlertDialog mDialog;
    private final BaseAdapter mAdapter = new BaseAdapter() {
        @Override
        public int getCount() {
            return mRows.size();
        }

        @Override
        public Object getItem(int position) {
            return mRows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return mRows.get(position).model == null && mRows.get(position).custom == null ? 0 : 1;
        }

        // Headers stay "enabled": ListView.setSelection() skips disabled rows, which hid the
        // first header while searching. pick() ignores taps on them.

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = mRows.get(position);
            TextView view = convertView instanceof TextView ? (TextView) convertView : newRowView(getItemViewType(position));
            if (row.model == null && row.custom == null) {
                Integer state = mStates.get(row.provider.id);
                String suffix = state == null || state == STATE_LOADING ? " · loading…"
                        : state == STATE_EMPTY ? " · no models listed" : "";
                view.setText(row.provider.name.toUpperCase(Locale.ROOT) + suffix);
            } else if (row.custom != null) {
                view.setText(mActivity.getString(R.string.agent_model_use_custom, row.custom, row.provider.name));
                view.setTextColor(color(R.color.agent_link));
                view.setBackgroundResource(R.drawable.agent_bg_row);
                view.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
            } else {
                boolean current = row.provider.id.equals(mActiveId) && row.model.equals(mCurrentModel);
                view.setText((current ? "✓  " : "") + row.model);
                view.setTextColor(color(current ? R.color.agent_text_strong : R.color.agent_text));
                view.setTypeface(Typeface.DEFAULT, current ? Typeface.BOLD : Typeface.NORMAL);
                view.setBackgroundResource(current ? R.drawable.agent_bg_row_selected : R.drawable.agent_bg_row);
            }
            return view;
        }
    };

    public static void show(Activity activity, OnPicked onPicked) {
        new AgentModelPicker(activity, onPicked).open();
    }

    private AgentModelPicker(Activity activity, OnPicked onPicked) {
        mActivity = activity;
        mOnPicked = onPicked;
        AgentProviders.Provider active = AgentProviders.active(activity);
        mActiveId = active.id;
        mCurrentModel = com.termux.app.AgentPrefs.model(activity);
        // Active provider first, then the others in their saved order.
        mProviders.add(active);
        for (AgentProviders.Provider p : AgentProviders.list(activity)) {
            if (!p.id.equals(active.id)) {
                mProviders.add(p);
            }
        }
        for (AgentProviders.Provider p : mProviders) {
            List<String> cached = AgentProviders.cachedModels(activity, p.id);
            mModels.put(p.id, cached);
            mStates.put(p.id, STATE_LOADING);
        }
    }

    private void open() {
        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(4), dp(16), 0);

        // Reasoning effort for the active provider, so it can be changed from the chat header.
        TextView effortLabel = newRowView(0);
        effortLabel.setText(R.string.agent_settings_effort);
        effortLabel.setPadding(dp(4), dp(4), dp(4), dp(6));
        box.addView(effortLabel);
        LinearLayout effortRow = new LinearLayout(mActivity);
        effortRow.setOrientation(LinearLayout.HORIZONTAL);
        mEffortButtons.clear();
        for (String effort : AgentProviders.EFFORTS) {
            TextView button = new TextView(mActivity);
            button.setGravity(Gravity.CENTER);
            button.setMaxLines(1);
            button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            button.setPadding(0, dp(8), 0, dp(8));
            button.setText(AgentEffortDialog.label(mActivity, effort).split(" · ")[0]);
            button.setContentDescription(AgentEffortDialog.label(mActivity, effort));
            button.setOnClickListener(v -> {
                AgentProviders.setEffort(mActivity, mActiveId, effort);
                updateEffortButtons();
                mOnPicked.onPicked();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (!mEffortButtons.isEmpty()) {
                lp.leftMargin = dp(3);
            }
            effortRow.addView(button, lp);
            mEffortButtons.put(effort, button);
        }
        updateEffortButtons();
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.bottomMargin = dp(12);
        box.addView(effortRow, rowParams);

        EditText search = new EditText(mActivity);
        search.setHint(R.string.agent_model_search_hint);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setBackgroundResource(R.drawable.agent_bg_input);
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        search.setTextColor(color(R.color.agent_text));
        search.setHintTextColor(color(R.color.agent_text_tertiary));
        box.addView(search, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ListView list = new ListView(mActivity);
        list.setDivider(null);
        list.setSelector(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        list.setAdapter(mAdapter);
        list.setOnItemClickListener((parent, view, position, id) -> pick(mRows.get(position)));
        int height = Math.round(mActivity.getResources().getDisplayMetrics().heightPixels * 0.5f);
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height);
        listParams.topMargin = dp(8);
        box.addView(list, listParams);

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                mQuery = s.toString().trim();
                rebuild();
                list.setSelection(0);
            }
        });
        search.setOnEditorActionListener((v, actionId, event) -> {
            // Enter picks the first match (or the typed name).
            for (Row row : mRows) {
                if (row.model != null || row.custom != null) {
                    pick(row);
                    return true;
                }
            }
            return false;
        });

        rebuild();
        mDialog = new AlertDialog.Builder(mActivity)
                .setTitle(R.string.agent_model_title)
                .setView(box)
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .setNeutralButton(R.string.agent_providers_manage, (d, w) ->
                        mActivity.startActivity(new android.content.Intent(mActivity, AgentSettingsActivity.class)))
                .create();
        mDialog.show();
        // Scroll to the current model.
        for (int i = 0; i < mRows.size(); i++) {
            Row row = mRows.get(i);
            if (row.model != null && row.provider.id.equals(mActiveId) && row.model.equals(mCurrentModel)) {
                list.setSelection(Math.max(0, i - 2));
                break;
            }
        }
        refreshAll();
    }

    private void refreshAll() {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, mProviders.size()));
        for (AgentProviders.Provider p : mProviders) {
            pool.execute(() -> {
                List<String> models = AgentProviders.fetchModels(mActivity, p);
                mMain.post(() -> {
                    if (!models.isEmpty()) {
                        mModels.put(p.id, models);
                    }
                    mStates.put(p.id, models.isEmpty() && mModels.get(p.id).isEmpty() ? STATE_EMPTY : STATE_OK);
                    if (mDialog != null && mDialog.isShowing()) {
                        rebuild();
                    }
                });
            });
        }
        pool.shutdown();
    }

    private void rebuild() {
        mRows.clear();
        String[] terms = mQuery.toLowerCase(Locale.ROOT).split("\\s+");
        boolean exact = false;
        for (AgentProviders.Provider p : mProviders) {
            List<Row> matches = new ArrayList<>();
            List<String> models = new ArrayList<>(mModels.get(p.id));
            // The current model is always selectable even if the server doesn't list it.
            if (p.id.equals(mActiveId) && !TextUtils.isEmpty(mCurrentModel) && !models.contains(mCurrentModel)) {
                models.add(0, mCurrentModel);
            }
            String providerName = p.name.toLowerCase(Locale.ROOT);
            for (String m : models) {
                if (matches(m.toLowerCase(Locale.ROOT), providerName, terms)) {
                    matches.add(new Row(p, m, null));
                    exact |= m.equalsIgnoreCase(mQuery);
                }
            }
            Integer state = mStates.get(p.id);
            boolean showEmptyHeader = mQuery.isEmpty() && (state == null || state != STATE_OK);
            if (!matches.isEmpty() || showEmptyHeader) {
                mRows.add(new Row(p, null, null));
                mRows.addAll(matches);
            }
        }
        if (!mQuery.isEmpty() && !exact && !mQuery.contains(" ")) {
            mRows.add(new Row(mProviders.get(0), null, mQuery));
        }
        mAdapter.notifyDataSetChanged();
    }

    private static boolean matches(String model, String provider, String[] terms) {
        for (String t : terms) {
            if (!t.isEmpty() && !model.contains(t) && !provider.contains(t)) {
                return false;
            }
        }
        return true;
    }

    private final java.util.LinkedHashMap<String, TextView> mEffortButtons = new java.util.LinkedHashMap<>();

    private void updateEffortButtons() {
        String current = AgentProviders.effort(mActivity, AgentProviders.active(mActivity));
        for (java.util.Map.Entry<String, TextView> e : mEffortButtons.entrySet()) {
            boolean selected = e.getKey().equals(current);
            TextView b = e.getValue();
            b.setSelected(selected);
            b.setBackgroundResource(selected ? R.drawable.agent_bg_button_primary : R.drawable.agent_bg_button_neutral);
            b.setTextColor(color(selected ? R.color.agent_send_fg : R.color.agent_text));
        }
    }

    private void pick(Row row) {
        if (row.model == null && row.custom == null) {
            return; // Provider header.
        }
        String model = row.custom != null ? row.custom : row.model;
        if (TextUtils.isEmpty(model)) {
            return;
        }
        AgentProviders.activate(mActivity, row.provider.id, model);
        if (mDialog != null) {
            mDialog.dismiss();
        }
        mOnPicked.onPicked();
    }

    private TextView newRowView(int type) {
        TextView view = new TextView(mActivity);
        view.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        view.setGravity(Gravity.CENTER_VERTICAL);
        if (type == 0) {
            view.setPadding(dp(8), dp(14), dp(8), dp(4));
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            view.setLetterSpacing(0.06f);
            view.setTextColor(color(R.color.agent_text_tertiary));
        } else {
            view.setPadding(dp(12), dp(11), dp(12), dp(11));
            view.setMinHeight(dp(44));
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        }
        return view;
    }

    private int color(int res) {
        return ContextCompat.getColor(mActivity, res);
    }

    private int dp(int v) {
        return Math.round(v * mActivity.getResources().getDisplayMetrics().density);
    }
}
