package com.termux.app.activities;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.agent.core.plugin.PluginManifest;
import com.termux.agent.core.plugin.PluginRepo;
import com.termux.agent.core.plugin.Plugins;
import com.termux.agent.core.tool.CommandOutputListener;
import com.termux.agent.core.tool.ProcessCommandRunner;
import com.termux.app.AgentExtensions;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Plugins: browse the repositories, install, configure, update, turn off and remove plugins.
 * A plugin sets up software in Termux and gives the agent tools, MCP servers, skills and
 * instructions (see plugins/README.md).
 */
public final class AgentPluginsActivity extends AppCompatActivity {

    private static final String GUIDE_URL = "https://github.com/LucasCoraca/agentic-termux/blob/main/plugins/README.md";

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mBackground = Executors.newFixedThreadPool(3);
    private final OkHttpClient mHttp = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build();
    private final Map<String, Bitmap> mIcons = new HashMap<>();
    private final Set<String> mIconsLoading = new HashSet<>();
    /** Plugins being installed, updated or removed. */
    private final Set<String> mBusy = new HashSet<>();

    private AgentExtensions mExtensions;
    private Plugins mPlugins;
    private LinearLayout mContent;
    private List<PluginRepo> mRepos = new ArrayList<>();
    private final Map<String, String> mRepoErrors = new LinkedHashMap<>();
    private boolean mLoading;
    private boolean mDestroyed;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);
        mExtensions = AgentExtensions.get(this);
        mPlugins = mExtensions.plugins();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(R.color.agent_grouped_canvas));
        root.addView(topBar());
        ScrollView scroll = new ScrollView(this);
        mContent = new LinearLayout(this);
        mContent.setOrientation(LinearLayout.VERTICAL);
        mContent.setPadding(dp(16), 0, dp(16), dp(32));
        scroll.addView(mContent);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        render();
        loadRepos();
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        mBackground.shutdown();
        super.onDestroy();
    }

    // ---- data ------------------------------------------------------------------------------

    private void loadRepos() {
        mLoading = true;
        render();
        final List<String> urls = mExtensions.pluginRepos();
        mBackground.execute(() -> {
            List<PluginRepo> repos = new ArrayList<>();
            Map<String, String> errors = new LinkedHashMap<>();
            for (String url : urls) {
                try {
                    repos.add(PluginRepo.fetch(mHttp, url));
                } catch (Exception e) {
                    errors.put(url, e.getMessage() == null ? e.toString() : e.getMessage());
                }
            }
            mMain.post(() -> {
                mRepos = repos;
                mRepoErrors.clear();
                mRepoErrors.putAll(errors);
                mLoading = false;
                render();
            });
        });
    }

    /** The newest entry for a plugin id across the repositories (preferring the one it came from). */
    private PluginRepo.Entry available(String id, String fromRepo) {
        PluginRepo.Entry best = null;
        for (PluginRepo repo : mRepos) {
            for (PluginRepo.Entry e : repo.plugins) {
                if (!e.id.equals(id)) continue;
                if (e.repoUrl.equals(fromRepo)) return e;
                if (best == null || PluginRepo.compareVersions(e.version, best.version) > 0) best = e;
            }
        }
        return best;
    }

    // ---- rendering -------------------------------------------------------------------------

    private void render() {
        if (mDestroyed) return;
        mContent.removeAllViews();
        List<Plugins.Installed> installed = mPlugins.list();
        Set<String> installedIds = new HashSet<>();

        header(getString(R.string.agent_plugins_installed));
        if (installed.isEmpty()) {
            note(getString(R.string.agent_plugins_none_installed));
        }
        for (Plugins.Installed p : installed) {
            installedIds.add(p.id);
            installedCard(p);
        }

        header(getString(R.string.agent_plugins_available));
        if (mLoading && mRepos.isEmpty()) {
            note(getString(R.string.agent_plugins_loading));
        }
        int shown = 0;
        Set<String> seen = new HashSet<>();
        for (PluginRepo repo : mRepos) {
            for (PluginRepo.Entry e : repo.plugins) {
                if (installedIds.contains(e.id) || !seen.add(e.id)) continue;
                availableCard(e);
                shown++;
            }
        }
        if (!mLoading && shown == 0 && mRepoErrors.isEmpty()) {
            note(getString(R.string.agent_plugins_all_installed));
        }
        for (Map.Entry<String, String> err : mRepoErrors.entrySet()) {
            TextView t = note(getString(R.string.agent_plugins_repo_error, err.getKey(), err.getValue()));
            t.setTextColor(color(R.color.agent_error));
        }
        TextView guide = note(getString(R.string.agent_plugins_guide));
        guide.setTextColor(color(R.color.agent_link));
        guide.setOnClickListener(v -> openUrl(GUIDE_URL));
    }

    private void installedCard(Plugins.Installed p) {
        PluginManifest m = p.manifest;
        String name = m == null ? p.id : m.name;
        LinearLayout card = card();
        boolean busy = mBusy.contains(p.id);

        PluginRepo.Entry update = m == null ? null : available(p.id, p.repo);
        boolean hasUpdate = update != null && PluginRepo.compareVersions(update.version, m.version) > 0;

        SwitchCompat toggle = null;
        if (m != null) {
            toggle = new SwitchCompat(this);
            toggle.setChecked(p.enabled);
            int[][] states = {{android.R.attr.state_checked}, {}};
            toggle.setThumbTintList(new ColorStateList(states, new int[]{0xFFFFFFFF, 0xFFFFFFFF}));
            toggle.setTrackTintList(new ColorStateList(states, new int[]{color(R.color.agent_selection), color(R.color.agent_border_strong)}));
            toggle.setEnabled(!busy);
            toggle.setOnCheckedChangeListener((b, checked) -> {
                try {
                    mPlugins.setEnabled(p.id, checked);
                } catch (Exception e) {
                    toast(e.getMessage());
                }
                render();
            });
        }
        String meta = m == null ? "" : metaLine(m.version, m.author, p.repo.isEmpty() ? getString(R.string.agent_plugins_local) : mRepos.size() > 1 ? repoName(p.repo) : "");
        headerRow(card, p.id, name, meta, m != null ? p.iconFile() : null, null, toggle);

        TextView status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setPadding(0, dp(8), 0, 0);
        int statusColor = R.color.agent_text_secondary;
        String statusText;
        if (busy) {
            statusText = getString(R.string.agent_plugins_status_working);
        } else if (m == null) {
            statusText = getString(R.string.agent_plugins_status_broken, p.error);
            statusColor = R.color.agent_error;
        } else if (!p.setupDone()) {
            statusText = Plugins.SETUP_FAILED.equals(p.setup) ? getString(R.string.agent_plugins_status_setup_failed)
                    : getString(R.string.agent_plugins_status_setup_pending);
            statusColor = R.color.agent_error;
        } else if (!p.missing.isEmpty()) {
            List<String> labels = new ArrayList<>();
            for (PluginManifest.Field f : p.missing) labels.add(f.label);
            statusText = getString(R.string.agent_plugins_status_needs_settings, TextUtils.join(", ", labels));
            statusColor = R.color.agent_warning;
        } else if (!p.enabled) {
            statusText = getString(R.string.agent_plugins_status_off);
        } else {
            statusText = getString(R.string.agent_plugins_status_ready) + provides(m);
            statusColor = R.color.agent_success;
        }
        if (hasUpdate && !busy) {
            statusText += " · " + getString(R.string.agent_plugins_update_available, update.version);
        }
        status.setText(statusText);
        status.setTextColor(color(statusColor));
        card.addView(status);
        if (m != null && !m.description.isEmpty()) card.addView(description(m.description));

        LinearLayout buttons = buttonRow(card);
        if (m != null && !busy) {
            if (hasUpdate) {
                button(buttons, getString(R.string.agent_plugins_update_short), true, v -> confirmInstall(update, true));
            }
            if (!p.setupDone()) {
                button(buttons, getString(R.string.agent_plugins_run_setup), !hasUpdate, v -> runSetup(p.id, name));
            }
            if (!m.config.isEmpty()) {
                button(buttons, getString(R.string.agent_plugins_settings), !hasUpdate && p.setupDone() && !p.missing.isEmpty(),
                        v -> editSettings(p.id));
            }
        }
        if (!busy) button(buttons, getString(R.string.agent_plugins_remove), false, v -> confirmRemove(p.id, name));
        card.setOnClickListener(v -> {
            if (m != null) showDetails(m, p.dir.getAbsolutePath(), p.repo);
        });
    }

    private void availableCard(PluginRepo.Entry e) {
        LinearLayout card = card();
        headerRow(card, e.id, e.name, metaLine(e.version, e.author, mRepos.size() > 1 ? e.repoName : ""), null, e.iconUrl, null);
        if (!e.description.isEmpty()) card.addView(description(e.description));
        LinearLayout buttons = buttonRow(card);
        if (mBusy.contains(e.id)) {
            TextView t = new TextView(this);
            t.setText(R.string.agent_plugins_status_working);
            t.setTextColor(color(R.color.agent_text_secondary));
            buttons.addView(t);
        } else {
            button(buttons, getString(R.string.agent_plugins_install), true, v -> confirmInstall(e, false));
        }
        card.setOnClickListener(v -> confirmInstall(e, false));
    }

    private String provides(PluginManifest m) {
        List<String> parts = new ArrayList<>();
        if (!m.tools.isEmpty()) parts.add(getResources().getQuantityString(R.plurals.agent_plugins_tools, m.tools.size(), m.tools.size()));
        if (m.mcpServers.size() > 0) parts.add(getString(R.string.agent_plugins_mcp));
        if (!m.skills.isEmpty()) parts.add(getString(R.string.agent_plugins_skills));
        if (!m.shellEnv.isEmpty() || !m.prompt.isEmpty() && m.tools.isEmpty()) parts.add(getString(R.string.agent_plugins_shell_setup));
        return parts.isEmpty() ? "" : " · " + TextUtils.join(" · ", parts);
    }

    private static String metaLine(String version, String author, String source) {
        List<String> parts = new ArrayList<>();
        if (!TextUtils.isEmpty(version)) parts.add("v" + version);
        if (!TextUtils.isEmpty(author)) parts.add(author);
        if (!TextUtils.isEmpty(source)) parts.add(source);
        return TextUtils.join(" · ", parts);
    }

    private String repoName(String url) {
        for (PluginRepo r : mRepos) {
            if (r.url.equals(url)) return r.name;
        }
        Uri u = Uri.parse(url);
        return u.getHost() == null ? url : u.getHost();
    }

    // ---- actions ---------------------------------------------------------------------------

    private void confirmInstall(PluginRepo.Entry entry, boolean update) {
        mBusy.add(entry.id);
        render();
        mBackground.execute(() -> {
            try {
                PluginManifest m = PluginRepo.fetchManifest(mHttp, entry);
                mMain.post(() -> {
                    mBusy.remove(entry.id);
                    render();
                    if (mDestroyed) return;
                    new AlertDialog.Builder(this)
                            .setTitle(getString(update ? R.string.agent_plugins_update_title : R.string.agent_plugins_install_title, m.name))
                            .setMessage(summary(m, entry.repoName, true))
                            .setPositiveButton(update ? getString(R.string.agent_plugins_update, m.version) : getString(R.string.agent_plugins_install),
                                    (d, w) -> install(entry, m))
                            .setNegativeButton(R.string.agent_settings_cancel, null)
                            .show();
                });
            } catch (Exception ex) {
                mMain.post(() -> {
                    mBusy.remove(entry.id);
                    render();
                    toast(ex.getMessage());
                });
            }
        });
    }

    /** What a plugin does, for the install confirmation and the details dialog. */
    private String summary(PluginManifest m, String source, boolean warn) {
        StringBuilder sb = new StringBuilder();
        if (!m.description.isEmpty()) sb.append(m.description).append("\n\n");
        if (!m.packages.isEmpty()) sb.append(getString(R.string.agent_plugins_packages)).append(' ').append(TextUtils.join(", ", m.packages)).append("\n\n");
        if (!m.install.isEmpty()) sb.append(getString(R.string.agent_plugins_runs)).append("\n  ").append(m.install.trim()).append("\n\n");
        if (!m.tools.isEmpty()) {
            sb.append(getString(R.string.agent_plugins_gives_tools)).append('\n');
            for (PluginManifest.ToolDef t : m.tools) {
                sb.append("  • ").append(m.toolName(t)).append(t.autoApprove ? " " + getString(R.string.agent_plugins_tool_auto) : "").append('\n');
            }
            sb.append('\n');
        }
        if (m.mcpServers.size() > 0) {
            sb.append(getString(R.string.agent_plugins_gives_mcp)).append(' ').append(TextUtils.join(", ", m.mcpServers.keySet())).append("\n\n");
        }
        if (!m.shellEnv.isEmpty()) {
            sb.append(getString(R.string.agent_plugins_gives_env)).append(' ').append(TextUtils.join(", ", m.shellEnv)).append("\n\n");
        }
        if (!m.config.isEmpty()) {
            List<String> labels = new ArrayList<>();
            for (PluginManifest.Field f : m.config) labels.add(f.label);
            sb.append(getString(R.string.agent_plugins_asks_for)).append(' ').append(TextUtils.join(", ", labels)).append("\n\n");
        }
        if (!TextUtils.isEmpty(source)) sb.append(getString(R.string.agent_plugins_source)).append(' ').append(source).append('\n');
        if (!m.homepage.isEmpty()) sb.append(m.homepage).append('\n');
        if (warn) sb.append('\n').append(getString(R.string.agent_plugins_trust_warning));
        return sb.toString().trim();
    }

    private void install(PluginRepo.Entry entry, PluginManifest m) {
        LogDialog log = new LogDialog(getString(R.string.agent_plugins_installing, m.name));
        mBusy.add(entry.id);
        render();
        mBackground.execute(() -> {
            boolean ok;
            String error = null;
            try {
                PluginRepo.download(mHttp, entry, mPlugins, log);
                log.onOutput("\n");
                ok = setup(entry.id, log);
            } catch (Exception e) {
                ok = false;
                error = e.getMessage();
            }
            final boolean success = ok;
            final String err = error;
            mMain.post(() -> {
                mBusy.remove(entry.id);
                render();
                log.finish(success, err);
                Plugins.Installed p = mPlugins.get(entry.id);
                if (success && p != null && !p.missing.isEmpty()) {
                    log.dismiss();
                    editSettings(entry.id);
                }
            });
        });
    }

    private void runSetup(String id, String name) {
        LogDialog log = new LogDialog(getString(R.string.agent_plugins_setting_up, name));
        mBusy.add(id);
        render();
        mBackground.execute(() -> {
            boolean ok;
            String error = null;
            try {
                ok = setup(id, log);
            } catch (Exception e) {
                ok = false;
                error = e.getMessage();
            }
            final boolean success = ok;
            final String err = error;
            mMain.post(() -> {
                mBusy.remove(id);
                render();
                log.finish(success, err);
            });
        });
    }

    /** Runs the plugin's install command in the Termux shell. Background thread. */
    private boolean setup(String id, CommandOutputListener log) throws Exception {
        Plugins.Installed p = mPlugins.get(id);
        if (p != null && p.manifest != null && !p.manifest.install.isEmpty()) {
            log.onOutput("Then: " + p.manifest.install.trim() + "\n");
        }
        boolean ok = mPlugins.runSetup(id, runner(), log);
        log.onOutput(ok ? "\n" + getString(R.string.agent_plugins_setup_done) + "\n" : "\n" + getString(R.string.agent_plugins_setup_failed) + "\n");
        return ok;
    }

    private ProcessCommandRunner runner() {
        return new ProcessCommandRunner(AgentExtensions.shellPath(this), AgentExtensions.termuxEnv(this));
    }

    private void confirmRemove(String id, String name) {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.agent_plugins_remove_title, name))
                .setMessage(R.string.agent_plugins_remove_message)
                .setPositiveButton(R.string.agent_plugins_remove, (d, w) -> {
                    mBusy.add(id);
                    render();
                    mBackground.execute(() -> {
                        String error = null;
                        try {
                            mPlugins.remove(id, runner(), null);
                        } catch (Exception e) {
                            error = e.getMessage();
                        }
                        final String err = error;
                        mMain.post(() -> {
                            mBusy.remove(id);
                            render();
                            toast(err == null ? getString(R.string.agent_plugins_removed, name) : err);
                        });
                    });
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void showDetails(PluginManifest m, String dir, String repo) {
        String source = repo.isEmpty() ? dir : repoName(repo);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(m.name + " " + m.version)
                .setMessage(summary(m, source, false) + "\n\n" + getString(R.string.agent_plugins_folder) + " " + dir)
                .setPositiveButton(R.string.agent_plugins_close, null);
        if (!m.homepage.isEmpty()) b.setNeutralButton(R.string.agent_plugins_homepage, (d, w) -> openUrl(m.homepage));
        b.show();
    }

    private void editSettings(String id) {
        Plugins.Installed p = mPlugins.get(id);
        if (p == null || p.manifest == null) return;
        Map<String, String> saved = mPlugins.config(id);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        Map<String, View> inputs = new LinkedHashMap<>();
        for (PluginManifest.Field f : p.manifest.config) {
            String value = saved.containsKey(f.key) ? saved.get(f.key) : f.defaultValue;
            if (f.type == PluginManifest.FieldType.BOOLEAN) {
                CheckBox box = new CheckBox(this);
                box.setText(f.label);
                box.setChecked("true".equalsIgnoreCase(value) || "1".equals(value));
                form.addView(box);
                inputs.put(f.key, box);
            } else {
                TextView label = new TextView(this);
                label.setText(f.required ? f.label + " *" : f.label);
                label.setTextColor(color(R.color.agent_text));
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                label.setPadding(0, dp(12), 0, 0);
                form.addView(label);
                if (f.type == PluginManifest.FieldType.CHOICE && !f.options.isEmpty()) {
                    Spinner spinner = new Spinner(this);
                    spinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, f.options));
                    spinner.setSelection(Math.max(0, f.options.indexOf(value)));
                    form.addView(spinner);
                    inputs.put(f.key, spinner);
                } else {
                    EditText input = new EditText(this);
                    input.setSingleLine(true);
                    input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    input.setInputType(f.type == PluginManifest.FieldType.SECRET
                            ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                            : f.type == PluginManifest.FieldType.NUMBER ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED
                            : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                    input.setText(value);
                    input.setHint(f.defaultValue);
                    form.addView(input);
                    inputs.put(f.key, input);
                }
            }
            if (!f.help.isEmpty()) {
                TextView help = new TextView(this);
                help.setText(f.help);
                help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                help.setTextColor(color(R.color.agent_text_secondary));
                form.addView(help);
            }
        }
        TextView note = new TextView(this);
        note.setText(R.string.agent_plugins_settings_note);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        note.setTextColor(color(R.color.agent_text_tertiary));
        note.setPadding(0, dp(16), 0, 0);
        form.addView(note);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.agent_plugins_settings_title, p.manifest.name))
                .setView(scroll)
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> {
                    Map<String, String> values = new LinkedHashMap<>();
                    for (Map.Entry<String, View> e : inputs.entrySet()) {
                        View v = e.getValue();
                        String value = v instanceof CheckBox ? String.valueOf(((CheckBox) v).isChecked())
                                : v instanceof Spinner ? String.valueOf(((Spinner) v).getSelectedItem())
                                : ((EditText) v).getText().toString().trim();
                        values.put(e.getKey(), value);
                    }
                    try {
                        mPlugins.setConfig(id, values);
                        // Plugins with MCP servers reconnect with the new settings on the next run.
                        mBackground.execute(() -> mExtensions.hub().closeAll());
                    } catch (Exception ex) {
                        toast(ex.getMessage());
                    }
                    render();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void editRepos() {
        List<String> urls = mExtensions.pluginRepos();
        String[] items = urls.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_plugins_repos)
                .setItems(items, (d, which) -> new AlertDialog.Builder(this)
                        .setTitle(R.string.agent_plugins_repo_remove)
                        .setMessage(items[which])
                        .setPositiveButton(R.string.agent_plugins_remove, (d2, w2) -> {
                            List<String> next = new ArrayList<>(urls);
                            next.remove(which);
                            mExtensions.setPluginRepos(next);
                            loadRepos();
                        })
                        .setNegativeButton(R.string.agent_settings_cancel, null)
                        .show())
                .setPositiveButton(R.string.agent_plugins_repo_add, (d, w) -> addRepo())
                .setNeutralButton(R.string.agent_plugins_repo_reset, (d, w) -> {
                    mExtensions.setPluginRepos(Collections.singletonList(com.termux.app.AgentPrefs.DEFAULT_PLUGIN_REPO));
                    loadRepos();
                })
                .setNegativeButton(R.string.agent_plugins_close, null)
                .show();
    }

    private void addRepo() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("https://…/index.json");
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_plugins_repo_add_title)
                .setMessage(R.string.agent_plugins_repo_add_message)
                .setView(box)
                .setPositiveButton(R.string.agent_plugins_repo_add, (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (!url.startsWith("https://") && !url.startsWith("http://")) {
                        toast(getString(R.string.agent_plugins_repo_invalid));
                        return;
                    }
                    if (!url.endsWith(".json")) url = url.replaceAll("/+$", "") + "/index.json";
                    List<String> next = new ArrayList<>(mExtensions.pluginRepos());
                    if (!next.contains(url)) next.add(url);
                    mExtensions.setPluginRepos(next);
                    loadRepos();
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast(url);
        }
    }

    private void toast(String text) {
        if (!mDestroyed && text != null) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    /** A dialog that shows the install log as it comes, closable when done. */
    private final class LogDialog implements CommandOutputListener {
        private final TextView mText;
        private final ScrollView mScroll;
        private final AlertDialog mDialog;
        private final StringBuilder mLog = new StringBuilder();

        LogDialog(String title) {
            mText = new TextView(AgentPluginsActivity.this);
            mText.setTypeface(Typeface.MONOSPACE);
            mText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            mText.setTextColor(color(R.color.agent_text));
            mText.setTextIsSelectable(true);
            mText.setPadding(dp(20), dp(8), dp(20), dp(8));
            mScroll = new ScrollView(AgentPluginsActivity.this);
            mScroll.addView(mText);
            mDialog = new AlertDialog.Builder(AgentPluginsActivity.this)
                    .setTitle(title)
                    .setView(mScroll)
                    .setCancelable(false)
                    .setPositiveButton(R.string.agent_plugins_hide, null)
                    .show();
            mScroll.setLayoutParams(new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));
        }

        @Override
        public void onOutput(String delta) {
            append(delta);
        }

        @Override
        public void onError(String delta) {
            append(delta);
        }

        private void append(String delta) {
            mMain.post(() -> {
                mLog.append(delta.replace("\r", ""));
                // Keep the tail of long package manager logs.
                if (mLog.length() > 60000) mLog.delete(0, mLog.length() - 50000);
                mText.setText(mLog);
                mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
            });
        }

        void finish(boolean ok, String error) {
            if (error != null) append("\n" + error + "\n");
            mMain.post(() -> {
                if (mDestroyed) return;
                mDialog.setTitle(ok ? getString(R.string.agent_plugins_done) : getString(R.string.agent_plugins_failed));
                mDialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(R.string.agent_plugins_close);
            });
        }

        void dismiss() {
            if (!mDestroyed) mDialog.dismiss();
        }
    }

    // ---- views -----------------------------------------------------------------------------

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.setMinimumHeight(dp(56));
        bar.addView(iconButton(R.drawable.ic_oc_back, getString(R.string.agent_content_description_back), v -> finish()),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView title = new TextView(this);
        title.setText(R.string.agent_plugins_title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTextColor(color(R.color.agent_text));
        weight(title, 530);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(8));
        bar.addView(title, lp);
        bar.addView(iconButton(R.drawable.ic_oc_refresh, getString(R.string.agent_plugins_refresh), v -> loadRepos()),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        bar.addView(iconButton(R.drawable.ic_oc_settings, getString(R.string.agent_plugins_repos), v -> editRepos()),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    private ImageButton iconButton(int icon, String description, View.OnClickListener click) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setBackgroundResource(R.drawable.agent_bg_icon_button);
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.setContentDescription(description);
        b.setOnClickListener(click);
        return b;
    }

    private void header(String text) {
        TextView header = new TextView(this);
        header.setText(text);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.setTextColor(color(R.color.agent_text_secondary));
        weight(header, 600);
        header.setPadding(dp(16), dp(22), dp(16), dp(8));
        mContent.addView(header);
    }

    private TextView note(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTextColor(color(R.color.agent_text_secondary));
        t.setPadding(dp(16), dp(4), dp(16), dp(8));
        mContent.addView(t);
        return t;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(12));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(color(R.color.agent_grouped_card));
        bg.setCornerRadius(dp(12));
        bg.setStroke(Math.max(1, dp(1) / 2), color(R.color.agent_border));
        card.setBackground(bg);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            card.setForeground(ContextCompat.getDrawable(this, R.drawable.agent_bg_row));
        }
        card.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        mContent.addView(card, lp);
        return card;
    }

    private void headerRow(LinearLayout card, String id, String name, String meta, File iconFile, String iconUrl, View end) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setClipToOutline(true);
        android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
        mask.setCornerRadius(dp(10));
        icon.setBackground(mask);
        String key = iconFile != null ? iconFile.getAbsolutePath() : iconUrl;
        Bitmap bmp = key == null ? null : mIcons.get(key);
        icon.setImageBitmap(bmp != null ? bmp : letterIcon(name));
        if (bmp == null && !TextUtils.isEmpty(key)) loadIcon(key, iconFile, iconUrl);
        row.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(12), 0, dp(8), 0);
        TextView title = new TextView(this);
        title.setText(name);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTextColor(color(R.color.agent_text));
        weight(title, 600);
        texts.addView(title);
        if (!TextUtils.isEmpty(meta)) {
            TextView m = new TextView(this);
            m.setText(meta);
            m.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            m.setTextColor(color(R.color.agent_text_tertiary));
            m.setSingleLine(true);
            m.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(m);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (end != null) row.addView(end);
        card.addView(row);
    }

    private TextView description(String text) {
        TextView d = new TextView(this);
        d.setText(text);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        d.setTextColor(color(R.color.agent_body_text));
        d.setMaxLines(4);
        d.setEllipsize(TextUtils.TruncateAt.END);
        d.setPadding(0, dp(8), 0, 0);
        d.setLineSpacing(0, 1.1f);
        return d;
    }

    private LinearLayout buttonRow(LinearLayout card) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, 0);
        card.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private void button(LinearLayout row, String text, boolean primary, View.OnClickListener click) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        weight(b, 550);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setMinHeight(dp(36));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setBackgroundResource(primary ? R.drawable.agent_bg_button_primary : R.drawable.agent_bg_button_neutral);
        b.setTextColor(color(primary ? R.color.agent_send_fg : R.color.agent_text));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36));
        lp.setMarginStart(dp(8));
        row.addView(b, lp);
    }

    private Bitmap letterIcon(String name) {
        int size = dp(44);
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int[] palette = {0xFF3B5CF6, 0xFF17813E, 0xFF8E44AD, 0xFFB45309, 0xFF0E7490, 0xFFBE185D};
        p.setColor(palette[Math.abs(name.hashCode()) % palette.length]);
        c.drawRoundRect(new RectF(0, 0, size, size), dp(10), dp(10), p);
        p.setColor(0xFFFFFFFF);
        p.setTextSize(size * 0.46f);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextAlign(Paint.Align.CENTER);
        String letter = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT);
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(letter, size / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, p);
        return bmp;
    }

    private void loadIcon(String key, File file, String url) {
        if (!mIconsLoading.add(key)) return;
        mBackground.execute(() -> {
            Bitmap bmp = null;
            try {
                if (file != null) {
                    bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
                } else {
                    File cache = new File(new File(getCacheDir(), "plugin-icons"), Integer.toHexString(url.hashCode()) + ".png");
                    if (!cache.isFile()) {
                        try (Response r = mHttp.newCall(new Request.Builder().url(url).build()).execute()) {
                            if (r.isSuccessful() && r.body() != null && r.body().contentLength() < (2 << 20)) {
                                //noinspection ResultOfMethodCallIgnored
                                cache.getParentFile().mkdirs();
                                try (InputStream in = r.body().byteStream(); OutputStream out = new FileOutputStream(cache)) {
                                    byte[] buf = new byte[8192];
                                    int n;
                                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                                }
                            }
                        }
                    }
                    if (cache.isFile()) bmp = BitmapFactory.decodeFile(cache.getAbsolutePath());
                }
            } catch (Exception ignored) {
            }
            final Bitmap result = bmp;
            mMain.post(() -> {
                if (result != null) {
                    mIcons.put(key, result);
                    render();
                }
            });
        });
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
