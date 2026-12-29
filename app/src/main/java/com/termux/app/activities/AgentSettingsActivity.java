package com.termux.app.activities;

import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.AgentContextWindows;
import com.termux.app.AgentPrefs;
import com.termux.app.AgentExtensions;
import com.termux.agent.core.mcp.McpHub;
import com.termux.agent.core.mcp.McpServerConfig;
import com.termux.agent.core.skill.Skill;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.app.AgentTts;
import com.termux.app.AgentProviders;
import com.termux.app.AgentStt;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Agent settings as a grouped list, in the style of OpenCode for Android's settings. */
public final class AgentSettingsActivity extends AppCompatActivity {

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mBackground = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-settings");
        t.setDaemon(true);
        return t;
    });

    private LinearLayout mProvidersCard;
    private TextView mTestValue;
    private TextView mModelValue;
    private TextView mContextValue;
    private TextView mVisionValue;
    private TextView mEffortValue;
    private TextView mSystemPromptValue;
    private TextView mVoiceModelValue;
    private AgentStt mStt;
    private TextView mSttModelValue;
    private TextView mSttLanguageValue;
    private final AgentStt.Listener mSttListener = new AgentStt.Listener() {
        @Override
        public void onSttStateChanged() {
            refreshDictation();
        }

        @Override
        public void onSttText(String text) {
        }
    };
    private TextView mVoiceValue;
    private TextView mVoiceLanguageValue;
    private TextView mMcpValue;
    private TextView mPluginsValue;
    private TextView mSecretsValue;
    private TextView mCalendarValue;
    private TextView mNotificationAccessValue;
    private TextView mMemoryValue;
    private TextView mRoutinesValue;
    private TextView mSkillsValue;
    private AgentExtensions mExtensions;
    private TextView mVoiceSpeedValue;
    private AgentTts mTts;
    private final AgentTts.Listener mTtsListener = this::refreshVoice;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(R.color.agent_grouped_canvas));
        root.addView(topBar());

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), 0, dp(16), dp(32));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        SharedPreferences prefs = AgentPrefs.get(this);

        mProvidersCard = section(content, R.string.agent_settings_section_server);

        LinearLayout model = section(content, R.string.agent_settings_section_model);
        mModelValue = row(model, getString(R.string.agent_model_title), "", true, v -> pickModel());
        mContextValue = row(model, getString(R.string.agent_settings_context_window), "", true, v -> editContextWindow());
        mVisionValue = row(model, getString(R.string.agent_settings_vision), "", true, v -> pickVision());
        mEffortValue = row(model, getString(R.string.agent_settings_effort), "", true, v -> pickEffort());

        LinearLayout behavior = section(content, R.string.agent_settings_section_behavior);
        switchRow(behavior, getString(R.string.agent_settings_auto_compact),
                getString(R.string.agent_settings_auto_compact_desc), AgentPrefs.AUTO_COMPACT, true);
        switchRow(behavior, getString(R.string.agent_settings_default_free),
                getString(R.string.agent_settings_default_free_desc), AgentPrefs.DEFAULT_FREE_MODE, false);
        switchRow(behavior, getString(R.string.agent_settings_openui),
                getString(R.string.agent_settings_openui_desc), AgentPrefs.OPENUI, true);
        switchRow(behavior, getString(R.string.agent_settings_browser),
                getString(R.string.agent_settings_browser_desc), AgentPrefs.BROWSER, true);
        mSystemPromptValue = row(behavior, getString(R.string.agent_settings_system_prompt), "", true, v -> editSystemPrompt());
        mSystemPromptValue.setMaxLines(2);

        LinearLayout assistant = section(content, R.string.agent_settings_section_assistant);
        switchRow(assistant, getString(R.string.agent_settings_memory),
                getString(R.string.agent_settings_memory_desc), com.termux.app.AgentAssistant.PREF_MEMORY, true);
        mMemoryValue = row(assistant, getString(R.string.agent_memory_title), "", true,
                v -> startActivity(new android.content.Intent(this, AgentMemoryActivity.class)));
        mMemoryValue.setMaxLines(2);
        mRoutinesValue = row(assistant, getString(R.string.agent_routines_title), "", true,
                v -> startActivity(new android.content.Intent(this, AgentRoutinesActivity.class)));
        mRoutinesValue.setMaxLines(2);

        LinearLayout phone = section(content, R.string.agent_settings_section_phone);
        mCalendarValue = row(phone, getString(R.string.agent_settings_calendar), "", true, v -> {
            if (com.termux.app.AgentPhone.granted(this, android.Manifest.permission.READ_CALENDAR,
                    android.Manifest.permission.WRITE_CALENDAR)) {
                openAppDetails();
            } else {
                androidx.core.app.ActivityCompat.requestPermissions(this, new String[] {
                        android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR}, 1);
            }
        });
        mNotificationAccessValue = row(phone, getString(R.string.agent_settings_notifications), "", true, v -> {
            try {
                startActivity(new android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (RuntimeException e) {
                openAppDetails();
            }
        });

        LinearLayout car = section(content, R.string.agent_settings_section_car);
        switchRow(car, getString(R.string.agent_settings_car), getString(R.string.agent_settings_car_desc),
                com.termux.app.AgentCar.PREF_GREET, true);
        row(car, getString(R.string.agent_settings_car_setup), getString(R.string.agent_settings_car_note), false, null)
                .setMaxLines(10);

        LinearLayout secrets = section(content, R.string.agent_secrets_title);
        mSecretsValue = row(secrets, getString(R.string.agent_settings_secrets), "", true,
                v -> startActivity(new android.content.Intent(this, AgentSecretsActivity.class)));
        mSecretsValue.setMaxLines(2);

        mTts = AgentTts.get(this);
        LinearLayout voice = section(content, R.string.agent_settings_section_voice);
        mVoiceModelValue = row(voice, getString(R.string.agent_settings_voice_model), "", true, v -> pickVoiceModel());
        mVoiceLanguageValue = row(voice, getString(R.string.agent_settings_voice_language), "", true, v -> pickLanguage());
        mVoiceValue = row(voice, getString(R.string.agent_settings_voices), "", true, v -> pickVoiceLanguage());
        mVoiceSpeedValue = row(voice, getString(R.string.agent_settings_voice_speed), "", true, v -> pickSpeed());
        switchRow(voice, getString(R.string.agent_menu_read_aloud), getString(R.string.agent_settings_read_aloud_desc),
                AgentPrefs.TTS_AUTO_READ, false);

        mStt = AgentStt.get(this);
        LinearLayout dictation = section(content, R.string.agent_settings_section_dictation);
        mSttModelValue = row(dictation, getString(R.string.agent_settings_dictation_model), "", true, v -> pickSttModel());
        mSttLanguageValue = row(dictation, getString(R.string.agent_settings_dictation_language), "", true, v -> pickSttLanguage());

        mExtensions = AgentExtensions.get(this);
        LinearLayout ext = section(content, R.string.agent_settings_section_extensions);
        mPluginsValue = row(ext, getString(R.string.agent_plugins_title), "", true,
                v -> startActivity(new android.content.Intent(this, AgentPluginsActivity.class)));
        mMcpValue = row(ext, getString(R.string.agent_settings_mcp_servers), "", true, v -> showMcpServers());
        mMcpValue.setMaxLines(3);
        row(ext, getString(R.string.agent_settings_mcp_edit), "~/.agent/mcp.json", true, v -> editMcpConfig());
        mSkillsValue = row(ext, getString(R.string.agent_settings_skills), "", true, v -> showSkills());
        mSkillsValue.setMaxLines(2);

        LinearLayout about = section(content, R.string.agent_settings_section_about);
        row(about, getString(R.string.agent_settings_licenses), "", true, v -> showLicenses());

        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        mTts.addListener(mTtsListener);
        refreshVoice();
        mStt.addListener(mSttListener);
        refreshDictation();
        refreshExtensions(true);
        com.termux.agent.core.memory.MemoryStore memory = com.termux.app.AgentAssistant.memory(this);
        int remembered = memory.entries(com.termux.agent.core.memory.MemoryStore.USER).size()
                + memory.entries(com.termux.agent.core.memory.MemoryStore.NOTES).size();
        mMemoryValue.setText(remembered == 0 ? getString(R.string.agent_settings_memory_none)
                : getResources().getQuantityString(R.plurals.agent_settings_memory_count, remembered, remembered));
        java.util.List<String> routineNames = new java.util.ArrayList<>();
        for (com.termux.agent.core.routine.Routine r : com.termux.app.AgentAssistant.routines(this).list()) {
            routineNames.add(r.name);
        }
        mRoutinesValue.setText(routineNames.isEmpty() ? getString(R.string.agent_settings_routines_none)
                : TextUtils.join(", ", routineNames));
        refreshPhoneAccess();
        java.util.Set<String> secretNames = com.termux.app.AgentSecrets.list(this).keySet();
        mSecretsValue.setText(secretNames.isEmpty() ? getString(R.string.agent_settings_secrets_none)
                : TextUtils.join(", ", secretNames));
    }

    @Override
    protected void onStop() {
        mTts.removeListener(mTtsListener);
        mStt.removeListener(mSttListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        mBackground.shutdownNow();
        super.onDestroy();
    }

    private void refresh() {
        refreshProviders();
        AgentProviders.Provider active = AgentProviders.active(this);
        mModelValue.setText(AgentPrefs.model(this) + "\n" + active.name);
        int override = AgentPrefs.get(this).getInt(AgentPrefs.CONTEXT_WINDOW_OVERRIDE, 0);
        int detected = AgentContextWindows.cached(this, AgentPrefs.baseUrl(this), AgentPrefs.model(this));
        if (override > 0) {
            mContextValue.setText(String.format(Locale.US, "%,d tokens · set manually", override));
        } else if (detected > 0) {
            mContextValue.setText(String.format(Locale.US, "%,d tokens · %s", detected,
                    AgentContextWindows.cachedSource(this, AgentPrefs.baseUrl(this), AgentPrefs.model(this))));
        } else {
            mContextValue.setText(R.string.agent_context_window_auto);
        }
        String vision = AgentContextWindows.visionOverride(this, AgentPrefs.baseUrl(this), AgentPrefs.model(this));
        if (AgentContextWindows.VISION_ON.equals(vision)) {
            mVisionValue.setText(R.string.agent_settings_vision_on);
        } else if (AgentContextWindows.VISION_OFF.equals(vision)) {
            mVisionValue.setText(R.string.agent_settings_vision_off);
        } else {
            Boolean visionDetected = AgentContextWindows.cachedVision(this, AgentPrefs.baseUrl(this), AgentPrefs.model(this));
            mVisionValue.setText(visionDetected == null ? R.string.agent_settings_vision_detected_unknown
                    : visionDetected ? R.string.agent_settings_vision_detected_yes : R.string.agent_settings_vision_detected_no);
        }
        mEffortValue.setText(AgentEffortDialog.label(this, AgentProviders.effort(this, active)));
        mSystemPromptValue.setText(AgentPrefs.systemPrompt(this));
    }

    /** Reasoning effort, stored per API provider. */
    private void pickEffort() {
        AgentEffortDialog.show(this, this::refresh);
    }

    /** Per-model override for image input, for servers that don't report it (or report it wrong). */
    private void pickVision() {
        String base = AgentPrefs.baseUrl(this);
        String model = AgentPrefs.model(this);
        String[] modes = {AgentContextWindows.VISION_AUTO, AgentContextWindows.VISION_ON, AgentContextWindows.VISION_OFF};
        String[] labels = {getString(R.string.agent_settings_vision_auto), getString(R.string.agent_settings_vision_on),
                getString(R.string.agent_settings_vision_off)};
        String current = AgentContextWindows.visionOverride(this, base, model);
        int checked = 0;
        for (int i = 0; i < modes.length; i++) {
            if (modes[i].equals(current)) {
                checked = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.agent_settings_vision) + " · " + model)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    AgentContextWindows.setVisionOverride(this, base, model, modes[which]);
                    d.dismiss();
                    refresh();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    // ---- actions ----

    private void testConnection() {
        mTestValue.setText(R.string.agent_settings_testing);
        String base = AgentPrefs.baseUrl(this);
        String key = AgentPrefs.apiKey(this);
        String model = AgentPrefs.model(this);
        mBackground.execute(() -> {
            List<String> models = AgentContextWindows.listModels(base, key);
            int window = AgentContextWindows.detect(this, base, key, model);
            mMain.post(() -> {
                if (isFinishing()) {
                    return;
                }
                StringBuilder sb = new StringBuilder();
                if (models.isEmpty() && window <= 0) {
                    sb.append("No answer from /v1/models — check the URL and key");
                    mTestValue.setTextColor(color(R.color.agent_error));
                } else {
                    sb.append("Connected · ").append(models.size()).append(models.size() == 1 ? " model" : " models");
                    if (!models.isEmpty() && !models.contains(model)) {
                        sb.append(" · current model not listed");
                    }
                    if (window > 0) {
                        sb.append(String.format(Locale.US, " · context %,d", window));
                    }
                    mTestValue.setTextColor(color(R.color.agent_text_secondary));
                }
                mTestValue.setText(sb.toString());
                refresh();
            });
        });
    }

    private void detectAsync() {
        String base = AgentPrefs.baseUrl(this);
        String key = AgentPrefs.apiKey(this);
        String model = AgentPrefs.model(this);
        mBackground.execute(() -> {
            AgentContextWindows.detect(this, base, key, model);
            AgentContextWindows.detectVision(this, base, key, model);
            mMain.post(() -> {
                if (!isFinishing()) {
                    refresh();
                }
            });
        });
    }

    private void pickModel() {
        AgentModelPicker.show(this, () -> {
            refresh();
            detectAsync();
        });
    }

    // ---- providers ----

    private void refreshProviders() {
        mProvidersCard.removeAllViews();
        AgentProviders.Provider active = AgentProviders.active(this);
        for (AgentProviders.Provider p : AgentProviders.list(this)) {
            boolean isActive = p.id.equals(active.id);
            String key = TextUtils.isEmpty(p.apiKey) ? "no API key" : "key ••••" + p.apiKey.substring(Math.max(0, p.apiKey.length() - 4));
            TextView value = row(mProvidersCard, (isActive ? "✓  " : "") + p.name,
                    p.baseUrl + "\n" + key + (isActive ? " · in use" : ""), true, v -> showProvider(p.id));
            if (isActive) {
                value.setTextColor(color(R.color.agent_text_secondary));
            }
        }
        row(mProvidersCard, getString(R.string.agent_providers_add), getString(R.string.agent_providers_add_desc), true,
                v -> addProvider());
        mTestValue = row(mProvidersCard, getString(R.string.agent_settings_test), active.name, false, v -> testConnection());
    }

    private void showProvider(String id) {
        AgentProviders.Provider p = AgentProviders.get(this, id);
        if (p == null) {
            return;
        }
        boolean isActive = p.id.equals(AgentProviders.active(this).id);
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (!isActive) {
            labels.add("Use this provider" + (TextUtils.isEmpty(p.model) ? "" : " (" + p.model + ")"));
            actions.add(() -> {
                AgentProviders.activate(this, p.id, null);
                refresh();
                detectAsync();
            });
        }
        labels.add("Edit name, URL or API key");
        actions.add(() -> providerForm(p, null));
        if (AgentProviders.list(this).size() > 1) {
            labels.add("Remove");
            actions.add(() -> confirm("Remove \"" + p.name + "\"?", () -> {
                AgentProviders.delete(this, p.id);
                refresh();
                detectAsync();
            }));
        }
        new AlertDialog.Builder(this)
                .setTitle(p.name)
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void addProvider() {
        String[] labels = new String[AgentProviders.PRESETS.length + 1];
        for (int i = 0; i < AgentProviders.PRESETS.length; i++) {
            labels[i] = AgentProviders.PRESETS[i][0] + "\n" + (AgentProviders.isClaudeCode(AgentProviders.PRESETS[i][1])
                    ? getString(R.string.agent_claude_code_preset) : AgentProviders.PRESETS[i][1]);
        }
        labels[labels.length - 1] = "Other OpenAI-compatible server…";
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_providers_add)
                .setItems(labels, (d, which) -> {
                    AgentProviders.Provider p = new AgentProviders.Provider();
                    if (which < AgentProviders.PRESETS.length) {
                        p.name = AgentProviders.PRESETS[which][0];
                        p.baseUrl = AgentProviders.PRESETS[which][1];
                    }
                    if (AgentProviders.isClaudeCode(p.baseUrl)) {
                        // Nothing to fill in: no address, no key. It signs in by itself on first use.
                        p.apiKey = "";
                        AgentProviders.save(this, p);
                        refresh();
                        new AlertDialog.Builder(this)
                                .setTitle(AgentProviders.CLAUDE_CODE_NAME)
                                .setMessage(R.string.agent_claude_code_about)
                                .setPositiveButton(android.R.string.ok, (d2, w2) -> pickModel())
                                .show();
                        return;
                    }
                    providerForm(null, p);
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    /** Edits {@code existing}, or creates a provider from {@code template}. */
    private void providerForm(AgentProviders.Provider existing, AgentProviders.Provider template) {
        AgentProviders.Provider source = existing != null ? existing : template;
        EditText name = input(source.name == null ? "" : source.name, "Name (e.g. OpenRouter)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false);
        EditText url = input(source.baseUrl == null ? "" : source.baseUrl, "Base URL (https://…/v1)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false);
        EditText key = input(source.apiKey == null ? "" : source.apiKey, "API key (optional)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, false);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        for (EditText e : new EditText[]{name, url, key}) {
            form.addView(e, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing != null ? existing.name : getString(R.string.agent_providers_add))
                .setView(form)
                .setPositiveButton(R.string.agent_settings_save, null)
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String u = url.getText().toString().trim();
            if (!u.matches("(?i)(https?|claude-code)://.+")) {
                url.setError("Enter an http:// or https:// URL");
                return;
            }
            AgentProviders.Provider p = existing != null ? existing.copy() : new AgentProviders.Provider();
            p.name = name.getText().toString().trim();
            p.baseUrl = u.replaceAll("/+$", "");
            p.apiKey = key.getText().toString().trim();
            AgentProviders.Provider saved = AgentProviders.save(this, p);
            dialog.dismiss();
            refresh();
            detectAsync();
            if (existing == null) {
                // New provider: pick one of its models right away (this also switches to it).
                Toast.makeText(this, "Pick a model from " + saved.name, Toast.LENGTH_SHORT).show();
                pickModel();
            }
        }));
        dialog.show();
    }

    private void editContextWindow() {
        int override = AgentPrefs.get(this).getInt(AgentPrefs.CONTEXT_WINDOW_OVERRIDE, 0);
        int detected = AgentContextWindows.cached(this, AgentPrefs.baseUrl(this), AgentPrefs.model(this));
        EditText input = input(override > 0 ? String.valueOf(override) : "",
                detected > 0 ? getString(R.string.agent_context_window_detected, String.format(Locale.US, "%,d", detected))
                        : getString(R.string.agent_context_window_auto),
                InputType.TYPE_CLASS_NUMBER, false);
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_context_window_hint)
                .setView(wrap(input))
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> {
                    int value;
                    try {
                        value = Math.max(0, Integer.parseInt(input.getText().toString().trim()));
                    } catch (NumberFormatException e) {
                        value = 0;
                    }
                    AgentPrefs.get(this).edit().putInt(AgentPrefs.CONTEXT_WINDOW_OVERRIDE, value).apply();
                    refresh();
                })
                .setNeutralButton(R.string.agent_settings_detect_again, (d, w) -> {
                    mContextValue.setText(R.string.agent_settings_testing);
                    detectAsync();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void editSystemPrompt() {
        EditText input = input(AgentPrefs.systemPrompt(this), "", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, true);
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_system_prompt)
                .setView(wrap(input))
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> {
                    AgentPrefs.get(this).edit().putString(AgentPrefs.SYSTEM_PROMPT, input.getText().toString()).apply();
                    refresh();
                })
                .setNeutralButton(R.string.agent_settings_reset, (d, w) -> {
                    AgentPrefs.get(this).edit().remove(AgentPrefs.SYSTEM_PROMPT).apply();
                    refresh();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void showLicenses() {
        StringBuilder sb = new StringBuilder();
        sb.append("Visual design adapted from OpenCode for Android — MIT License, Copyright (c) 2026 Anomaly.\n")
                .append("Icons: Material Symbols — Apache License 2.0.\n\n");
        for (String name : new String[]{"TTS-NOTICE.txt", "Inter-OFL.txt", "OpenMono-OFL.txt"}) {
            try (InputStream in = getAssets().open("licenses/" + name)) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                sb.append("──── ").append(name.replace("-OFL.txt", "")).append(" ────\n")
                        .append(new String(out.toByteArray(), StandardCharsets.UTF_8)).append("\n\n");
            } catch (Exception ignored) {
            }
        }
        TextView text = new TextView(this);
        text.setText(sb.toString());
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        text.setTextColor(color(R.color.agent_text_secondary));
        text.setPadding(dp(20), dp(8), dp(20), dp(8));
        text.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_licenses)
                .setView(scroll)
                .setPositiveButton(R.string.agent_context_close, null)
                .show();
    }

    // ---- voice ----

    private void refreshVoice() {
        if (mVoiceModelValue == null) {
            return;
        }
        String error = mTts.takeError();
        String selected = mTts.selectedModelId();
        AgentTts.Model model = AgentTts.model(selected);
        String downloading = mTts.downloadingId();
        String status;
        if (downloading != null) {
            if (mTts.isInstalling()) {
                status = "Installing…";
            } else {
                float p = mTts.downloadProgress();
                status = p >= 0
                        ? String.format(Locale.US, "Downloading %d%% · %d / %d MB", Math.round(p * 100),
                        mTts.downloadedBytes() / 1_000_000, mTts.downloadTotal() / 1_000_000)
                        : String.format(Locale.US, "Downloading · %d MB", mTts.downloadedBytes() / 1_000_000);
            }
            status = AgentTts.model(downloading).title + "\n" + status;
        } else if (mTts.isInstalled(selected)) {
            status = model.title + "\nReady · runs on this device";
        } else {
            status = model.title + "\nNot downloaded · " + model.sizeMb + " MB · tap to download";
        }
        if (error != null) {
            status += "\n" + error;
        }
        mVoiceModelValue.setText(status);
        mVoiceModelValue.setTextColor(color(error != null ? R.color.agent_error : R.color.agent_text_secondary));
        String languageSetting = mTts.languageSetting();
        mVoiceLanguageValue.setText(AgentTts.LANGUAGE_AUTO.equals(languageSetting)
                ? getString(R.string.agent_settings_voice_language_auto) : AgentTts.language(languageSetting).name);
        StringBuilder voices = new StringBuilder();
        for (AgentTts.Language l : AgentTts.LANGUAGES) {
            if (voices.length() > 0) {
                voices.append(" · ");
            }
            voices.append(l.code.toUpperCase(Locale.ROOT)).append(' ')
                    .append(AgentTts.VOICES[AgentTts.voiceIndex(mTts.voiceFor(l.code))][1]);
        }
        mVoiceValue.setText(voices);
        mVoiceSpeedValue.setText(String.format(Locale.US, "%.2g×", AgentPrefs.get(this).getFloat(AgentPrefs.TTS_SPEED, 1.0f)));
    }

    // ---- dictation ----

    private void refreshDictation() {
        if (mSttModelValue == null) {
            return;
        }
        String error = mStt.takeError();
        String selected = mStt.selectedModelId();
        AgentStt.Model model = AgentStt.model(selected);
        String downloading = mStt.downloadingId();
        String status;
        if (downloading != null) {
            float p = mStt.downloadProgress();
            status = AgentStt.model(downloading).title + "\n" + String.format(Locale.US,
                    "Downloading %d%% · %d / %d MB", Math.round(Math.max(0, p) * 100),
                    mStt.downloadedBytes() / 1_048_576, mStt.downloadTotal() / 1_048_576);
        } else if (mStt.isInstalled(selected)) {
            status = model.title + "\nReady · tap the mic next to the message box";
        } else {
            status = model.title + "\nNot downloaded · " + model.sizeMb + " MB · tap to download";
        }
        if (error != null) {
            status += "\n" + error;
        }
        mSttModelValue.setText(status);
        mSttModelValue.setTextColor(color(error != null ? R.color.agent_error : R.color.agent_text_secondary));
        String language = mStt.languageSetting();
        mSttLanguageValue.setText(AgentStt.LANGUAGE_AUTO.equals(language)
                ? getString(R.string.agent_settings_dictation_language_auto) : AgentStt.languageName(language));
    }

    private void pickSttModel() {
        String selected = mStt.selectedModelId();
        String[] labels = new String[AgentStt.MODELS.length];
        for (int i = 0; i < labels.length; i++) {
            AgentStt.Model m = AgentStt.MODELS[i];
            labels[i] = (m.id.equals(selected) ? "✓  " : "     ") + m.title + "\n      " + m.description + " · "
                    + (mStt.isInstalled(m.id) ? "downloaded" : m.sizeMb + " MB");
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_dictation_model)
                .setItems(labels, (d, which) -> sttModelActions(AgentStt.MODELS[which]))
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void sttModelActions(AgentStt.Model model) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(model.title);
        if (mStt.isInstalled(model.id)) {
            dialog.setMessage("Downloaded. Speech is transcribed on this device; audio never leaves the phone.")
                    .setPositiveButton(R.string.agent_settings_voice_use, (d, w) -> selectSttModel(model.id))
                    .setNeutralButton(R.string.agent_delete, (d, w) -> {
                        mStt.delete(model.id);
                        refreshDictation();
                    });
        } else if (mStt.downloadingId() != null) {
            dialog.setMessage("Another download is in progress.");
        } else {
            dialog.setMessage(String.format(Locale.US, "%s.\n\nDownload %d MB from huggingface.co? "
                    + "Use Wi-Fi if you can. Dictation then works offline.", model.description, model.sizeMb))
                    .setPositiveButton(R.string.agent_settings_voice_download, (d, w) -> {
                        selectSttModel(model.id);
                        mStt.download(model.id);
                    });
        }
        dialog.setNegativeButton(R.string.agent_settings_cancel, null).show();
    }

    private void selectSttModel(String id) {
        if (!id.equals(mStt.selectedModelId())) {
            mStt.selectModel(id);
            mStt.unload();
        }
        refreshDictation();
    }

    private void pickSttLanguage() {
        String current = mStt.languageSetting();
        String[] labels = new String[AgentStt.LANGUAGES.length + 1];
        labels[0] = (AgentStt.LANGUAGE_AUTO.equals(current) ? "✓  " : "     ")
                + getString(R.string.agent_settings_dictation_language_auto);
        for (int i = 0; i < AgentStt.LANGUAGES.length; i++) {
            labels[i + 1] = (AgentStt.LANGUAGES[i][0].equals(current) ? "✓  " : "     ") + AgentStt.LANGUAGES[i][1];
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_dictation_language)
                .setItems(labels, (d, which) -> {
                    String value = which == 0 ? AgentStt.LANGUAGE_AUTO : AgentStt.LANGUAGES[which - 1][0];
                    AgentPrefs.get(this).edit().putString(AgentPrefs.STT_LANGUAGE, value).apply();
                    refreshDictation();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void pickVoiceModel() {
        String selected = mTts.selectedModelId();
        String[] labels = new String[AgentTts.MODELS.length];
        for (int i = 0; i < labels.length; i++) {
            AgentTts.Model m = AgentTts.MODELS[i];
            labels[i] = (m.id.equals(selected) ? "✓  " : "     ") + m.title + "\n      "
                    + (mTts.isInstalled(m.id) ? "Downloaded" : m.sizeMb + " MB download");
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_voice_model)
                .setItems(labels, (d, which) -> voiceModelActions(AgentTts.MODELS[which]))
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void voiceModelActions(AgentTts.Model model) {
        boolean installed = mTts.isInstalled(model.id);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(model.title);
        if (installed) {
            dialog.setMessage("Downloaded. Speech is generated on this device; nothing is sent to a server.")
                    .setPositiveButton(R.string.agent_settings_voice_use, (d, w) -> selectVoiceModel(model.id))
                    .setNeutralButton(R.string.agent_delete, (d, w) -> {
                        mTts.delete(model.id);
                        refreshVoice();
                    });
        } else if (mTts.downloadingId() != null) {
            dialog.setMessage("Another download is in progress.");
        } else {
            dialog.setMessage(String.format(Locale.US, "Download %d MB from github.com/k2-fsa/sherpa-onnx? "
                    + "Use Wi-Fi if you can. The model then runs fully offline.", model.sizeMb))
                    .setPositiveButton(R.string.agent_settings_voice_download, (d, w) -> {
                        selectVoiceModel(model.id);
                        mTts.download(model.id);
                    });
        }
        dialog.setNegativeButton(R.string.agent_settings_cancel, null).show();
    }

    private void selectVoiceModel(String id) {
        if (!id.equals(mTts.selectedModelId())) {
            AgentPrefs.get(this).edit().putString(AgentPrefs.TTS_MODEL, id).apply();
            mTts.unload();
        }
        refreshVoice();
    }

    private void pickLanguage() {
        String current = mTts.languageSetting();
        String[] labels = new String[AgentTts.LANGUAGES.length + 1];
        labels[0] = (AgentTts.LANGUAGE_AUTO.equals(current) ? "✓  " : "     ") + getString(R.string.agent_settings_voice_language_auto);
        for (int i = 0; i < AgentTts.LANGUAGES.length; i++) {
            AgentTts.Language l = AgentTts.LANGUAGES[i];
            labels[i + 1] = (l.code.equals(current) ? "✓  " : "     ") + l.name;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_voice_language)
                .setItems(labels, (d, which) -> {
                    String value = which == 0 ? AgentTts.LANGUAGE_AUTO : AgentTts.LANGUAGES[which - 1].code;
                    AgentPrefs.get(this).edit().putString(AgentPrefs.TTS_LANGUAGE, value).apply();
                    refreshVoice();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    /** First pick a language, then its voice. */
    private void pickVoiceLanguage() {
        String[] labels = new String[AgentTts.LANGUAGES.length];
        for (int i = 0; i < labels.length; i++) {
            AgentTts.Language l = AgentTts.LANGUAGES[i];
            labels[i] = l.name + "  ·  " + AgentTts.voiceLabel(mTts.voiceFor(l.code));
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_voices)
                .setItems(labels, (d, which) -> pickVoice(AgentTts.LANGUAGES[which]))
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void pickVoice(AgentTts.Language language) {
        String current = mTts.voiceFor(language.code);
        java.util.List<String> ids = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        for (String[] v : AgentTts.VOICES) {
            if (v[2].equals(language.code)) {
                ids.add(v[0]);
                labels.add((v[0].equals(current) ? "✓  " : "     ") + v[1] + "  ·  " + v[3]);
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(language.name)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    mTts.setVoiceFor(language.code, ids.get(which));
                    refreshVoice();
                    preview(language.code);
                    pickVoice(language); // Stay in the list to compare voices.
                })
                .setNegativeButton(R.string.agent_settings_done, null)
                .show();
    }

    private void pickSpeed() {
        final float[] speeds = {0.8f, 0.9f, 1.0f, 1.1f, 1.25f, 1.5f};
        float current = AgentPrefs.get(this).getFloat(AgentPrefs.TTS_SPEED, 1.0f);
        String[] labels = new String[speeds.length];
        for (int i = 0; i < speeds.length; i++) {
            labels[i] = (Math.abs(speeds[i] - current) < 0.01f ? "✓  " : "     ") + String.format(Locale.US, "%.2g×", speeds[i]);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_voice_speed)
                .setItems(labels, (d, which) -> {
                    AgentPrefs.get(this).edit().putFloat(AgentPrefs.TTS_SPEED, speeds[which]).apply();
                    refreshVoice();
                    String setting = mTts.languageSetting();
                    preview(AgentTts.LANGUAGE_AUTO.equals(setting) ? AgentTts.LANGUAGES[0].code : setting);
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void preview(String languageCode) {
        if (mTts.isReady()) {
            mTts.speakSample(languageCode);
        } else {
            Toast.makeText(this, R.string.agent_tts_not_ready, Toast.LENGTH_SHORT).show();
        }
    }

    // ---- MCP servers & skills ----

    private boolean mSyncing;

    /** Updates the rows; with {@code connect}, also (re)connects servers in the background. */
    private void refreshExtensions(boolean connect) {
        if (mMcpValue == null) {
            return;
        }
        List<McpServerConfig> configs = mExtensions.loadMcpConfig();
        String error = mExtensions.configError();
        String summary;
        if (error != null) {
            summary = "mcp.json: " + error;
        } else if (configs.isEmpty()) {
            summary = getString(R.string.agent_settings_mcp_none);
        } else if (mSyncing) {
            summary = configs.size() + " configured · connecting…";
        } else {
            summary = AgentExtensions.summarize(mExtensions.hub().statuses());
            if (summary.isEmpty()) {
                summary = configs.size() + " configured";
            }
        }
        mMcpValue.setText(summary);
        mMcpValue.setTextColor(color(error != null || (!mSyncing && summary.contains("failed"))
                ? R.color.agent_error : R.color.agent_text_secondary));
        List<com.termux.agent.core.plugin.Plugins.Installed> plugins = mExtensions.plugins().list();
        if (plugins.isEmpty()) {
            mPluginsValue.setText(R.string.agent_plugins_settings_row_summary_none);
        } else {
            List<String> names = new java.util.ArrayList<>();
            for (com.termux.agent.core.plugin.Plugins.Installed p : plugins) {
                names.add(p.manifest == null ? p.id : p.ready() ? p.manifest.name : p.manifest.name + " (" + getString(
                        p.enabled ? R.string.agent_plugins_status_needs_settings_short : R.string.agent_plugins_status_off).toLowerCase(java.util.Locale.ROOT) + ")");
            }
            mPluginsValue.setText(TextUtils.join(", ", names));
        }
        List<Skill> skills = mExtensions.skills();
        if (skills.isEmpty()) {
            mSkillsValue.setText(R.string.agent_settings_skills_none);
        } else {
            StringBuilder names = new StringBuilder();
            for (Skill sk : skills) {
                names.append(names.length() > 0 ? ", " : "").append(sk.name);
            }
            mSkillsValue.setText(skills.size() + " · " + names);
        }
        if (connect && error == null && !configs.isEmpty() && !mSyncing && mExtensions.needsConnecting()) {
            mSyncing = true;
            refreshExtensions(false);
            mBackground.execute(() -> {
                mExtensions.syncMcp(20_000);
                mMain.post(() -> {
                    mSyncing = false;
                    if (!isFinishing()) {
                        refreshExtensions(false);
                    }
                });
            });
        }
    }

    private void reconnectAll() {
        for (McpHub.Status st : mExtensions.hub().statuses()) {
            mExtensions.hub().disconnect(st.name);
        }
        refreshExtensions(true);
    }

    private void showMcpServers() {
        List<McpServerConfig> configs = mExtensions.loadMcpConfig();
        if (mExtensions.configError() != null) {
            editMcpConfig();
            return;
        }
        if (configs.isEmpty()) {
            addMcpServer();
            return;
        }
        java.util.Map<String, McpHub.Status> byName = new java.util.HashMap<>();
        for (McpHub.Status st : mExtensions.hub().statuses()) {
            byName.put(st.name, st);
        }
        String[] labels = new String[configs.size()];
        for (int i = 0; i < labels.length; i++) {
            McpServerConfig c = configs.get(i);
            labels[i] = c.name + "\n" + stateLabel(c, byName.get(c.name));
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_mcp_servers)
                .setItems(labels, (d, which) -> showMcpServer(configs.get(which), byName.get(configs.get(which).name)))
                .setPositiveButton(R.string.agent_settings_mcp_add, (d, w) -> addMcpServer())
                .setNeutralButton(R.string.agent_settings_mcp_reconnect, (d, w) -> reconnectAll())
                .setNegativeButton(R.string.agent_settings_done, null)
                .show();
    }

    private String stateLabel(McpServerConfig c, McpHub.Status st) {
        if (!c.enabled) {
            return "Off";
        }
        if (st == null) {
            return "Not connected yet";
        }
        switch (st.state) {
            case CONNECTED:
                return "Connected · " + st.toolCount + " tools" + (st.detail.isEmpty() ? "" : " · " + st.detail);
            case FAILED:
                return "Failed · " + st.detail;
            case CONNECTING:
                return "Connecting…";
            default:
                return "Off";
        }
    }

    private void showMcpServer(McpServerConfig c, McpHub.Status st) {
        StringBuilder msg = new StringBuilder();
        msg.append(c.type == McpServerConfig.Type.STDIO ? "Command: " : (c.type == McpServerConfig.Type.SSE ? "SSE: " : "URL: "))
                .append(c.target()).append("\n\n").append(stateLabel(c, st));
        List<String> tools = mExtensions.hub().toolNames(c.name);
        if (!tools.isEmpty()) {
            msg.append("\n\nTools:\n");
            for (String t : tools) {
                msg.append("• ").append(t).append('\n');
            }
        }
        TextView body = new TextView(this);
        body.setText(msg.toString().trim());
        body.setTextIsSelectable(true);
        body.setTextColor(color(R.color.agent_text));
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(body);
        new AlertDialog.Builder(this)
                .setTitle(c.name)
                .setView(wrap(scroll))
                .setPositiveButton(c.enabled ? "Turn off" : "Turn on", (d, w) -> editServerEntry(c.name, entry -> {
                    entry.remove("enabled");
                    if (c.enabled) {
                        entry.addProperty("disabled", true);
                    } else {
                        entry.remove("disabled");
                    }
                }))
                .setNeutralButton(R.string.agent_delete, (d, w) -> confirm("Remove \"" + c.name + "\"?", () ->
                        editServerEntry(c.name, null)))
                .setNegativeButton(R.string.agent_settings_mcp_reconnect, (d, w) -> {
                    mExtensions.hub().disconnect(c.name);
                    refreshExtensions(true);
                })
                .show();
    }

    private interface EntryEdit {
        void edit(JsonObject entry);
    }

    /** Edits (or with a null edit, removes) one server in mcp.json, keeping the rest as is. */
    private void editServerEntry(String name, EntryEdit edit) {
        try {
            JsonObject root = JsonParser.parseString(mExtensions.readMcpConfig()).getAsJsonObject();
            JsonObject servers = serversObject(root);
            if (edit == null) {
                servers.remove(name);
            } else if (servers.has(name) && servers.get(name).isJsonObject()) {
                edit.edit(servers.getAsJsonObject(name));
            }
            mExtensions.writeMcpConfig(new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n");
            mExtensions.hub().disconnect(name);
            refreshExtensions(true);
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static JsonObject serversObject(JsonObject root) {
        for (String key : new String[]{"mcpServers", "mcp", "servers"}) {
            if (root.has(key) && root.get(key).isJsonObject()) {
                return root.getAsJsonObject(key);
            }
        }
        JsonObject servers = new JsonObject();
        root.add("mcpServers", servers);
        return servers;
    }

    private void addMcpServer() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText name = input("", getString(R.string.agent_settings_mcp_name), InputType.TYPE_CLASS_TEXT, false);
        EditText target = input("", getString(R.string.agent_settings_mcp_target_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false);
        box.addView(name);
        box.addView(target);
        TextView tip = new TextView(this);
        tip.setText("Commands run in Termux (install node/python first). For headers, env vars or tokens, use Edit mcp.json.");
        tip.setTextColor(color(R.color.agent_text_secondary));
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tip.setPadding(0, dp(8), 0, 0);
        box.addView(tip);
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_mcp_add)
                .setView(wrap(box))
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> {
                    String n = name.getText().toString().trim();
                    String t = target.getText().toString().trim();
                    if (n.isEmpty() || t.isEmpty()) {
                        Toast.makeText(this, "Name and command/URL are required", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    JsonObject entry = new JsonObject();
                    if (t.matches("(?i)^https?://.*")) {
                        entry.addProperty("url", t);
                        if (t.replaceAll("/+$", "").endsWith("/sse")) {
                            entry.addProperty("type", "sse");
                        }
                    } else {
                        List<String> argv = splitCommand(t);
                        entry.addProperty("command", argv.get(0));
                        JsonArray args = new JsonArray();
                        for (int i = 1; i < argv.size(); i++) {
                            args.add(argv.get(i));
                        }
                        entry.add("args", args);
                    }
                    try {
                        JsonObject root = JsonParser.parseString(mExtensions.readMcpConfig()).getAsJsonObject();
                        serversObject(root).add(n, entry);
                        mExtensions.writeMcpConfig(new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n");
                        refreshExtensions(true);
                    } catch (Exception e) {
                        Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    /** Splits a command line on spaces, honoring single and double quotes. */
    static List<String> splitCommand(String line) {
        List<String> out = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean any = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    cur.append(ch);
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                any = true;
            } else if (Character.isWhitespace(ch)) {
                if (cur.length() > 0 || any) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    any = false;
                }
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0 || any) {
            out.add(cur.toString());
        }
        return out;
    }

    private void editMcpConfig() {
        EditText input = input(mExtensions.readMcpConfig(), "", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, true);
        input.setTypeface(android.graphics.Typeface.MONOSPACE);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        input.setMaxLines(18);
        input.setHorizontallyScrolling(false);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("~/.agent/mcp.json")
                .setView(wrap(input))
                .setPositiveButton(R.string.agent_settings_save, null)
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .create();
        dialog.setOnShowListener(di -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                mExtensions.writeMcpConfig(input.getText().toString());
                dialog.dismiss();
                refreshExtensions(true);
            } catch (IllegalArgumentException e) {
                input.setError(e.getMessage()); // Keep the dialog open so nothing is lost.
            } catch (java.io.IOException e) {
                Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }));
        dialog.show();
    }

    private void showSkills() {
        List<Skill> skills = mExtensions.skills();
        if (skills.isEmpty()) {
            newSkill();
            return;
        }
        String[] labels = new String[skills.size()];
        for (int i = 0; i < labels.length; i++) {
            Skill sk = skills.get(i);
            String d = sk.description.length() > 120 ? sk.description.substring(0, 120) + "…" : sk.description;
            labels[i] = "/" + sk.name + "\n" + d;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_skills)
                .setItems(labels, (d, which) -> showSkill(skills.get(which)))
                .setPositiveButton(R.string.agent_settings_skill_new, (d, w) -> newSkill())
                .setNegativeButton(R.string.agent_settings_done, null)
                .show();
    }

    private void showSkill(Skill skill) {
        String text;
        try {
            text = AgentExtensions.readFile(skill.file);
        } catch (java.io.IOException e) {
            text = e.getMessage();
        }
        EditText editor = input(text, "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, true);
        editor.setTypeface(android.graphics.Typeface.MONOSPACE);
        editor.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        editor.setMaxLines(18);
        new AlertDialog.Builder(this)
                .setTitle(skill.dir.getAbsolutePath().replace(AgentExtensions.home(this).getAbsolutePath(), "~"))
                .setView(wrap(editor))
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> {
                    try {
                        AgentExtensions.writeFile(skill.file, editor.getText().toString());
                        refreshExtensions(false);
                    } catch (java.io.IOException e) {
                        Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton(R.string.agent_delete, (d, w) -> confirm("Delete the skill \"" + skill.name + "\" and its folder?", () -> {
                    AgentExtensions.deleteRecursively(skill.dir);
                    refreshExtensions(false);
                }))
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void newSkill() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText name = input("", getString(R.string.agent_settings_mcp_name), InputType.TYPE_CLASS_TEXT, false);
        EditText description = input("", getString(R.string.agent_settings_skill_description_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true);
        description.setMinLines(2);
        box.addView(name);
        box.addView(description);
        TextView tip = new TextView(this);
        tip.setText("Skills live in ~/.agent/skills/<name>/SKILL.md (~/.claude/skills works too). "
                + "Copy skill folders there, or ask the agent to write one. Type /name in the chat to run one directly.");
        tip.setTextColor(color(R.color.agent_text_secondary));
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tip.setPadding(0, dp(8), 0, 0);
        box.addView(tip);
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_settings_skill_new)
                .setView(wrap(box))
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> {
                    try {
                        mExtensions.createSkill(name.getText().toString(), description.getText().toString());
                        refreshExtensions(false);
                        showSkills();
                    } catch (java.io.IOException e) {
                        Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void refreshPhoneAccess() {
        boolean calendar = com.termux.app.AgentPhone.granted(this, android.Manifest.permission.READ_CALENDAR,
                android.Manifest.permission.WRITE_CALENDAR);
        mCalendarValue.setText(calendar ? R.string.agent_settings_calendar_on : R.string.agent_settings_calendar_off);
        mNotificationAccessValue.setText(com.termux.app.AgentNotificationListener.enabled(this)
                ? R.string.agent_settings_notifications_on : R.string.agent_settings_notifications_off);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshPhoneAccess();
    }

    private void openAppDetails() {
        startActivity(new android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + getPackageName())));
    }

    private void confirm(String message, Runnable action) {
        new AlertDialog.Builder(this)
                .setMessage(message)
                .setPositiveButton(R.string.agent_delete, (d, w) -> action.run())
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }


    // ---- building blocks ----

    private interface OnText {
        void onText(String value);
    }

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.setMinimumHeight(dp(56));
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_oc_back);
        back.setBackgroundResource(R.drawable.agent_bg_icon_button);
        back.setPadding(dp(12), dp(12), dp(12), dp(12));
        back.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        back.setContentDescription(getString(R.string.agent_content_description_back));
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView title = new TextView(this);
        title.setText(R.string.agent_settings_title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTextColor(color(R.color.agent_text));
        weight(title, 530);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(8));
        bar.addView(title, lp);
        return bar;
    }

    private LinearLayout section(LinearLayout parent, int titleRes) {
        TextView header = new TextView(this);
        header.setText(titleRes);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.setTextColor(color(R.color.agent_text_secondary));
        weight(header, 600);
        header.setPadding(dp(16), dp(22), dp(16), dp(8));
        parent.addView(header);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(color(R.color.agent_grouped_card));
        bg.setCornerRadius(dp(10));
        bg.setStroke(Math.max(1, dp(1) / 2), color(R.color.agent_border));
        card.setBackground(bg);
        card.setClipToOutline(true);
        parent.addView(card);
        return card;
    }

    private void divider(LinearLayout card) {
        if (card.getChildCount() == 0) {
            return;
        }
        View line = new View(this);
        line.setBackgroundColor(color(R.color.agent_row_divider));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
        lp.setMarginStart(dp(16));
        card.addView(line, lp);
    }

    /** A title with the value underneath; returns the value view. */
    private TextView row(LinearLayout card, String title, String value, boolean chevron, View.OnClickListener click) {
        divider(card);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(16), dp(10), dp(12), dp(10));
        row.setBackgroundResource(R.drawable.agent_bg_row);
        row.setOnClickListener(click);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setTextColor(color(R.color.agent_text));
        texts.addView(titleView);
        TextView valueView = new TextView(this);
        valueView.setText(value);
        valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        valueView.setTextColor(color(R.color.agent_text_secondary));
        valueView.setSingleLine(false);
        valueView.setMaxLines(3);
        valueView.setEllipsize(TextUtils.TruncateAt.END);
        valueView.setPadding(0, dp(2), 0, 0);
        texts.addView(valueView);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (chevron) {
            android.widget.ImageView icon = new android.widget.ImageView(this);
            icon.setImageResource(R.drawable.ic_oc_chevron);
            icon.setImageTintList(ColorStateList.valueOf(color(R.color.agent_text_tertiary)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(16), dp(16));
            lp.setMarginStart(dp(8));
            row.addView(icon, lp);
        }
        card.addView(row);
        return valueView;
    }

    private void switchRow(LinearLayout card, String title, String subtitle, String key, boolean def) {
        SharedPreferences prefs = AgentPrefs.get(this);
        SwitchCompat toggle = new SwitchCompat(this);
        toggle.setChecked(prefs.getBoolean(key, def));
        int[][] states = {{android.R.attr.state_checked}, {}};
        toggle.setThumbTintList(new ColorStateList(states, new int[]{0xFFFFFFFF, 0xFFFFFFFF}));
        toggle.setTrackTintList(new ColorStateList(states,
                new int[]{color(R.color.agent_selection), color(R.color.agent_border_strong)}));
        toggle.setOnCheckedChangeListener((b, checked) -> prefs.edit().putBoolean(key, checked).apply());
        TextView value = row(card, title, subtitle, false, v -> toggle.toggle());
        LinearLayout row = (LinearLayout) ((View) value.getParent()).getParent();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(12));
        row.addView(toggle, lp);
    }

    private void editText(int titleRes, String current, String hint, int inputType, boolean multiline, OnText onSave) {
        EditText input = input(current, hint, inputType, multiline);
        new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setView(wrap(input))
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> onSave.onText(input.getText().toString().trim()))
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private EditText input(String text, String hint, int inputType, boolean multiline) {
        EditText input = new EditText(this);
        input.setInputType(inputType);
        input.setText(text);
        input.setHint(hint);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        if (multiline) {
            input.setMinLines(4);
            input.setMaxLines(12);
            input.setGravity(Gravity.TOP | Gravity.START);
        } else {
            input.setSingleLine(true);
            input.setSelection(input.getText().length());
        }
        return input;
    }

    private View wrap(View child) {
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(child, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private void weight(TextView view, int weight) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            view.setFontVariationSettings("'wght' " + weight);
        }
    }

    private int color(int res) {
        return ContextCompat.getColor(this, res);
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
