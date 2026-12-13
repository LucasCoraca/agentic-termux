package com.termux.app.activities;

import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.agent.core.memory.MemoryStore;
import com.termux.app.AgentAssistant;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

import java.util.List;

/** What the agent remembers between conversations: read it, correct it, or remove it. */
public final class AgentMemoryActivity extends AppCompatActivity {

    private AgentSettingsUi mUi;
    private MemoryStore mStore;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);
        mStore = AgentAssistant.memory(this);
        mUi = new AgentSettingsUi(this, R.string.agent_memory_title);
    }

    @Override
    protected void onStart() {
        super.onStart();
        refresh();
    }

    private void refresh() {
        mUi.content.removeAllViews();
        mUi.note(getString(R.string.agent_memory_intro));
        part(MemoryStore.USER, R.string.agent_memory_user);
        part(MemoryStore.NOTES, R.string.agent_memory_notes);
        if (!mStore.isEmpty()) {
            LinearLayout actions = mUi.section(null);
            mUi.row(actions, getString(R.string.agent_memory_clear), getString(R.string.agent_memory_clear_desc), false,
                    v -> new AlertDialog.Builder(this)
                            .setTitle(R.string.agent_memory_clear)
                            .setMessage(R.string.agent_memory_clear_confirm)
                            .setPositiveButton(R.string.agent_delete, (d, w) -> {
                                save(MemoryStore.USER, new java.util.ArrayList<>());
                                save(MemoryStore.NOTES, new java.util.ArrayList<>());
                            })
                            .setNegativeButton(R.string.agent_settings_cancel, null)
                            .show());
        }
    }

    private void part(String target, int titleRes) {
        List<String> entries = mStore.entries(target);
        LinearLayout card = mUi.section(getString(titleRes) + " · "
                + getString(R.string.agent_memory_used, mStore.used(target), MemoryStore.limit(target)));
        for (int i = 0; i < entries.size(); i++) {
            final int index = i;
            mUi.row(card, entries.get(i), null, true, v -> edit(target, index));
        }
        mUi.row(card, getString(R.string.agent_memory_add),
                getString(MemoryStore.USER.equals(target) ? R.string.agent_memory_add_user : R.string.agent_memory_add_notes),
                true, v -> edit(target, -1));
    }

    /** Edits the entry at {@code index}, or adds one when it is -1. */
    private void edit(String target, int index) {
        List<String> entries = mStore.entries(target);
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMinLines(3);
        input.setMaxLines(10);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setText(index < 0 ? "" : entries.get(index));
        input.setHint(MemoryStore.USER.equals(target) ? R.string.agent_memory_hint_user : R.string.agent_memory_hint_notes);
        input.setSelection(input.getText().length());
        LinearLayout box = new LinearLayout(this);
        box.setPadding(mUi.dp(20), mUi.dp(8), mUi.dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(index < 0 ? R.string.agent_memory_add : R.string.agent_memory_edit)
                .setView(box)
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> {
                    String text = input.getText().toString().trim();
                    if (index < 0) {
                        if (!text.isEmpty()) {
                            entries.add(text);
                        }
                    } else if (text.isEmpty()) {
                        entries.remove(index);
                    } else {
                        entries.set(index, text);
                    }
                    save(target, entries);
                })
                .setNegativeButton(R.string.agent_settings_cancel, null);
        if (index >= 0) {
            builder.setNeutralButton(R.string.agent_delete, (d, w) -> {
                entries.remove(index);
                save(target, entries);
            });
        }
        AlertDialog dialog = builder.show();
        if (index >= 0) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(mUi.color(R.color.agent_error));
        }
    }

    private void save(String target, List<String> entries) {
        try {
            mStore.setEntries(target, entries);
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, getString(R.string.agent_memory_full, MemoryStore.limit(target)), Toast.LENGTH_LONG).show();
        } catch (java.io.IOException e) {
            Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
        }
        refresh();
    }
}
