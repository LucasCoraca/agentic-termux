package com.termux.app.activities;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import com.termux.R;
import com.termux.agent.core.routine.Routine;
import com.termux.agent.core.routine.RoutineStore;
import com.termux.agent.core.routine.Schedule;
import com.termux.app.AgentAssistant;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** The tasks the agent does on a schedule: see, add, change, pause, run now, delete. */
public final class AgentRoutinesActivity extends AppCompatActivity {

    private AgentSettingsUi mUi;
    private RoutineStore mStore;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);
        mStore = AgentAssistant.routines(this);
        mUi = new AgentSettingsUi(this, R.string.agent_routines_title);
    }

    @Override
    protected void onStart() {
        super.onStart();
        refresh();
    }

    private void refresh() {
        mUi.content.removeAllViews();
        mUi.note(getString(R.string.agent_routines_intro));
        List<Routine> all = mStore.list();
        if (!all.isEmpty()) {
            LinearLayout list = mUi.section(getResources().getQuantityString(R.plurals.agent_routines_count, all.size(), all.size()));
            for (Routine r : all) {
                mUi.row(list, r.name, summary(r), true, v -> edit(r));
            }
        }
        LinearLayout actions = mUi.section(all.isEmpty() ? getString(R.string.agent_routines_none) : null);
        mUi.row(actions, getString(R.string.agent_routine_add), getString(R.string.agent_routine_add_desc), true, v -> edit(null));

        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && power != null
                && !power.isIgnoringBatteryOptimizations(getPackageName()) && !all.isEmpty()) {
            LinearLayout battery = mUi.section(getString(R.string.agent_routines_battery_title));
            mUi.row(battery, getString(R.string.agent_routines_battery), getString(R.string.agent_routines_battery_desc), true, v -> {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (RuntimeException e) {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            });
        }
        mUi.note(getString(R.string.agent_routines_footer));
    }

    private String summary(Routine r) {
        StringBuilder sb = new StringBuilder(r.schedule);
        sb.append('\n');
        if (r.enabled && r.nextRunAt > 0) {
            sb.append(getString(R.string.agent_routine_next, time(r.nextRunAt)));
        } else if (r.failures >= RoutineStore.MAX_FAILURES) {
            sb.append(getString(R.string.agent_routine_paused_failed));
        } else if (r.lastRunAt > 0 && onceOnly(r)) {
            sb.append(getString(R.string.agent_routine_done));
        } else {
            sb.append(getString(R.string.agent_routine_paused));
        }
        if (r.lastRunAt > 0) {
            sb.append('\n').append(getString(R.string.agent_routine_last, time(r.lastRunAt), status(r)));
        }
        if (r.allTools()) {
            sb.append('\n').append(getString(R.string.agent_routine_all_tools_on));
        }
        return sb.toString();
    }

    private static boolean onceOnly(Routine r) {
        try {
            return RoutineStore.schedule(r).once();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private String status(Routine r) {
        switch (r.lastStatus) {
            case Routine.STATUS_OK:
                return getString(R.string.agent_routine_status_ok);
            case Routine.STATUS_SILENT:
                return getString(R.string.agent_routine_status_silent);
            case Routine.STATUS_ERROR:
                return getString(R.string.agent_routine_status_error);
            case Routine.STATUS_RUNNING:
                return getString(R.string.agent_routine_status_running);
            default:
                return r.lastStatus;
        }
    }

    private static String time(long millis) {
        return new SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(new Date(millis));
    }

    /** The form for a routine; null makes a new one. */
    private void edit(Routine existing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(mUi.dp(22), mUi.dp(4), mUi.dp(22), 0);

        box.addView(mUi.label(R.string.agent_routine_name_label));
        EditText name = field(existing == null ? "" : existing.name, R.string.agent_routine_name_hint, false);
        box.addView(name);

        box.addView(mUi.label(R.string.agent_routine_prompt_label));
        EditText prompt = field(existing == null ? "" : existing.prompt, R.string.agent_routine_prompt_hint, true);
        box.addView(prompt);

        box.addView(mUi.label(R.string.agent_routine_schedule_label));
        EditText schedule = field(existing == null ? "" : existing.schedule, R.string.agent_routine_schedule_hint, false);
        schedule.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(schedule);
        TextView when = new TextView(this);
        when.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        when.setTextColor(mUi.color(R.color.agent_text_secondary));
        when.setPadding(mUi.dp(4), 0, mUi.dp(4), 0);
        when.setText(R.string.agent_routine_schedule_help);
        box.addView(when);
        schedule.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (s.toString().trim().isEmpty()) {
                    when.setText(R.string.agent_routine_schedule_help);
                    return;
                }
                try {
                    long now = System.currentTimeMillis();
                    long next = Schedule.parse(s.toString(), now, TimeZone.getDefault()).next(now);
                    when.setText(next > 0 ? getString(R.string.agent_routine_next, time(next))
                            : getString(R.string.agent_routine_time_passed));
                } catch (IllegalArgumentException e) {
                    when.setText(R.string.agent_routine_schedule_help);
                }
            }
        });

        SwitchCompat allTools = toggle(R.string.agent_routine_all_tools, existing != null && existing.allTools());
        box.addView(allTools);
        TextView allToolsHelp = new TextView(this);
        allToolsHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        allToolsHelp.setTextColor(mUi.color(R.color.agent_text_secondary));
        allToolsHelp.setPadding(mUi.dp(4), 0, mUi.dp(4), 0);
        allToolsHelp.setText(R.string.agent_routine_all_tools_desc);
        box.addView(allToolsHelp);
        SwitchCompat enabled = existing == null ? null : toggle(R.string.agent_routine_enabled, existing.enabled);
        if (enabled != null) {
            box.addView(enabled);
        }
        if (existing != null && !TextUtils.isEmpty(existing.lastResult)) {
            box.addView(mUi.label(R.string.agent_routine_last_result));
            TextView last = new TextView(this);
            last.setText(existing.lastResult);
            last.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            last.setTextColor(mUi.color(R.color.agent_text_secondary));
            last.setPadding(mUi.dp(4), mUi.dp(4), mUi.dp(4), 0);
            box.addView(last);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(existing == null ? getString(R.string.agent_routine_add) : existing.name)
                .setView(scroll)
                .setPositiveButton(R.string.agent_settings_save, null)
                .setNegativeButton(R.string.agent_settings_cancel, null);
        if (existing != null) {
            builder.setNeutralButton(R.string.agent_routine_more, null);
        }
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            long now = System.currentTimeMillis();
            try {
                Routine saved = existing == null
                        ? mStore.create(name.getText().toString(), prompt.getText().toString(), schedule.getText().toString(), now)
                        : mStore.update(existing.id, name.getText().toString(), prompt.getText().toString(),
                                schedule.getText().toString(), now);
                mStore.setTools(saved.id, allTools.isChecked() ? Routine.TOOLS_ALL : Routine.TOOLS_READ);
                if (enabled != null && enabled.isChecked() != saved.enabled) {
                    mStore.setEnabled(saved.id, enabled.isChecked(), now);
                }
                dialog.dismiss();
                refresh();
            } catch (IllegalArgumentException e) {
                Toast.makeText(this, capitalize(e.getMessage()), Toast.LENGTH_LONG).show();
            } catch (java.io.IOException e) {
                Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
            }
        });
        if (existing != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle(existing.name)
                    .setItems(new String[] {getString(R.string.agent_routine_run_now), getString(R.string.agent_delete)}, (d, which) -> {
                        dialog.dismiss();
                        if (which == 0) {
                            AgentAssistant.run(this, existing.id);
                            Toast.makeText(this, getString(R.string.agent_routine_started, existing.name), Toast.LENGTH_SHORT).show();
                            mUi.content.postDelayed(this::refresh, 1500);
                        } else {
                            confirmDelete(existing);
                        }
                    })
                    .setNegativeButton(R.string.agent_settings_cancel, null)
                    .show());
        }
    }

    private void confirmDelete(Routine routine) {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.agent_routine_delete_title, routine.name))
                .setMessage(R.string.agent_routine_delete_text)
                .setPositiveButton(R.string.agent_delete, (d, w) -> {
                    try {
                        mStore.delete(routine.id);
                    } catch (java.io.IOException e) {
                        Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
                    }
                    refresh();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private static String capitalize(String text) {
        return TextUtils.isEmpty(text) ? "" : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private EditText field(String text, int hintRes, boolean multiline) {
        EditText input = new EditText(this);
        input.setText(text);
        input.setHint(hintRes);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        if (multiline) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            input.setMinLines(3);
            input.setMaxLines(8);
            input.setGravity(Gravity.TOP | Gravity.START);
        } else {
            input.setSingleLine(true);
        }
        return input;
    }

    private SwitchCompat toggle(int textRes, boolean checked) {
        SwitchCompat toggle = new SwitchCompat(this);
        toggle.setText(textRes);
        toggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        toggle.setChecked(checked);
        toggle.setPadding(mUi.dp(4), mUi.dp(16), mUi.dp(4), mUi.dp(2));
        return toggle;
    }
}
