package com.termux.app.activities;

import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.agent.core.tool.Secrets;
import com.termux.app.AgentSecrets;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

import java.util.Map;

/**
 * The saved secrets, opened from the agent settings: what each is for and which account it
 * belongs to, with adding, changing and deleting. A saved value is never shown.
 */
public final class AgentSecretsActivity extends AppCompatActivity {

    /** What the user typed into {@link #form}. */
    public interface Entered {
        /**
         * {@code name} is null unless a name was asked for, {@code note} is null unless a
         * description was asked for, and {@code value} is empty when it may be left as it is.
         */
        void entered(String name, String login, String value, String note);
    }

    private LinearLayout mContent;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);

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
    }

    @Override
    protected void onStart() {
        super.onStart();
        refresh();
    }

    private void refresh() {
        mContent.removeAllViews();
        mContent.addView(note(getString(R.string.agent_secrets_intro), dp(8), dp(4)));

        Map<String, String> saved = AgentSecrets.list(this);
        if (!saved.isEmpty()) {
            LinearLayout list = section(getResources().getQuantityString(R.plurals.agent_secrets_count, saved.size(), saved.size()));
            for (Map.Entry<String, String> entry : saved.entrySet()) {
                String name = entry.getKey();
                String login = AgentSecrets.login(this, name);
                String description = entry.getValue();
                StringBuilder details = new StringBuilder();
                if (!TextUtils.isEmpty(description)) {
                    details.append(description);
                }
                if (!TextUtils.isEmpty(login)) {
                    details.append(details.length() == 0 ? "" : "\n").append(getString(R.string.agent_secrets_row_login, login));
                }
                if (details.length() == 0) {
                    details.append(getString(R.string.agent_secrets_row_no_description));
                }
                row(list, name, details.toString(), true, v -> edit(name, description, login));
            }
        }

        LinearLayout actions = section(saved.isEmpty() ? getString(R.string.agent_secrets_none) : null);
        row(actions, getString(R.string.agent_secret_add), getString(R.string.agent_secret_add_desc), true, v -> add());

        mContent.addView(note(getString(R.string.agent_secrets_footer), dp(14), 0));
    }

    private void add() {
        form(this, getString(R.string.agent_secret_add), null, true, true, true, null, null, false,
                getString(R.string.agent_settings_cancel), null, null,
                (name, login, value, note) -> {
                    save(name, value, note, login);
                });
    }

    private void edit(String name, String description, String login) {
        form(this, name, null, false, true, true, login, description, true,
                getString(R.string.agent_settings_cancel), null,
                () -> new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.agent_secret_delete_title, name))
                        .setMessage(R.string.agent_secret_delete_text)
                        .setPositiveButton(R.string.agent_delete, (d, w) -> {
                            AgentSecrets.delete(this, name);
                            Toast.makeText(this, getString(R.string.agent_secret_deleted, name), Toast.LENGTH_SHORT).show();
                            refresh();
                        })
                        .setNegativeButton(R.string.agent_settings_cancel, null)
                        .show(),
                (unused, newLogin, value, note) -> {
                    if (value.isEmpty()) {
                        AgentSecrets.putDetails(this, name, note, newLogin);
                        Toast.makeText(this, getString(R.string.agent_secret_saved, name), Toast.LENGTH_SHORT).show();
                        refresh();
                    } else {
                        save(name, value, note, newLogin);
                    }
                });
    }

    private void save(String name, String value, String note, String login) {
        try {
            AgentSecrets.put(this, name, value, note, login);
            Toast.makeText(this, getString(R.string.agent_secret_saved, name), Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.agent_secret_save_failed, String.valueOf(e.getMessage())), Toast.LENGTH_LONG).show();
        }
        refresh();
    }

    // ---- the form, also used when the agent asks for a secret ----

    /**
     * Shows a form for a secret: a masked field for the value and, as asked, labelled fields for
     * its name, what it is for and the account's login name (which is not masked). Save needs a
     * value unless {@code valueOptional}, and a name when one is asked for. {@code onDelete}
     * adds a Delete button.
     */
    public static AlertDialog form(Context context, String title, String message, boolean askName, boolean askNote,
                                   boolean askLogin, String login, String note, boolean valueOptional,
                                   String negativeLabel, Runnable onNegative, Runnable onDelete, Entered onSave) {
        float density = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(22 * density);
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, Math.round(4 * density), pad, 0);

        if (!TextUtils.isEmpty(message)) {
            TextView text = new TextView(context);
            text.setText(message);
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            text.setTextColor(ContextCompat.getColor(context, R.color.agent_text_secondary));
            text.setLineSpacing(0, 1.15f);
            text.setPadding(Math.round(4 * density), Math.round(4 * density), Math.round(4 * density), 0);
            box.addView(text);
        }

        final EditText nameInput = askName ? field(context, box, R.string.agent_secret_name_label,
                R.string.agent_secret_name_hint, "") : null;
        final TextView nameResult = askName ? new TextView(context) : null;
        if (nameInput != null) {
            nameInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            nameResult.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            nameResult.setTextColor(ContextCompat.getColor(context, R.color.agent_text_secondary));
            nameResult.setPadding(Math.round(4 * density), 0, Math.round(4 * density), 0);
            nameResult.setVisibility(View.GONE);
            box.addView(nameResult);
            // Names are stored in one form (GITHUB_TOKEN); show what the typed one becomes.
            nameInput.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    String name = Secrets.normalize(s.toString());
                    if (name == null) {
                        nameResult.setVisibility(View.GONE);
                        return;
                    }
                    boolean exists = AgentSecrets.list(context).containsKey(name);
                    nameResult.setText(context.getString(exists ? R.string.agent_secret_name_exists
                            : R.string.agent_secret_name_result, name));
                    nameResult.setVisibility(View.VISIBLE);
                }
            });
        }
        final EditText noteInput = askNote ? field(context, box, R.string.agent_secret_note_label,
                R.string.agent_secret_note_hint, note) : null;
        if (noteInput != null) {
            noteInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        }
        final EditText loginInput = askLogin ? field(context, box,
                askNote ? R.string.agent_secret_login_optional_label : R.string.agent_secret_login_label,
                R.string.agent_secret_login_hint, login) : null;
        if (loginInput != null) {
            loginInput.setId(R.id.agent_secret_login);
            loginInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        }
        final EditText valueInput = field(context, box,
                valueOptional ? R.string.agent_secret_value_new_label : R.string.agent_secret_value_label,
                valueOptional ? R.string.agent_secret_value_keep_hint : R.string.agent_secret_value_hint, "");
        valueInput.setId(R.id.agent_secret_value);
        valueInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        // Passwords are not offered to autofill or learned by the keyboard.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            valueInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        CheckBox show = new CheckBox(context);
        show.setText(R.string.agent_secret_show);
        show.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        show.setOnCheckedChangeListener((button, checked) -> {
            int at = valueInput.getSelectionEnd();
            valueInput.setInputType(InputType.TYPE_CLASS_TEXT | (checked
                    ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            valueInput.setSelection(Math.max(0, at));
        });
        LinearLayout.LayoutParams showLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        showLp.topMargin = Math.round(2 * density);
        box.addView(show, showLp);

        ScrollView scroll = new ScrollView(context);
        scroll.addView(box);
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton(R.string.agent_secret_save, null)
                .setNegativeButton(negativeLabel, (d, w) -> {
                    if (onNegative != null) {
                        onNegative.run();
                    }
                });
        if (onDelete != null) {
            builder.setNeutralButton(R.string.agent_delete, (d, w) -> onDelete.run());
        }
        AlertDialog dialog = builder.create();
        // The window is kept out of screenshots and the recent apps picture.
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.show();
        if (onDelete != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(ContextCompat.getColor(context, R.color.agent_error));
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = nameInput == null ? null : Secrets.normalize(nameInput.getText().toString());
            String value = valueInput.getText().toString();
            if (nameInput != null && name == null) {
                nameInput.setError(context.getString(R.string.agent_secret_need_name));
                nameInput.requestFocus();
                return;
            }
            if (nameInput != null && AgentSecrets.list(context).containsKey(name)) {
                nameInput.setError(context.getString(R.string.agent_secret_name_exists, name));
                nameInput.requestFocus();
                return;
            }
            if (value.isEmpty() && !valueOptional) {
                valueInput.setError(context.getString(R.string.agent_secret_need_value));
                valueInput.requestFocus();
                return;
            }
            valueInput.setText("");
            dialog.dismiss();
            onSave.entered(name, loginInput == null ? "" : loginInput.getText().toString().trim(), value,
                    noteInput == null ? null : noteInput.getText().toString().trim());
        });
        return dialog;
    }

    /** A small label with a one-line field under it. */
    private static EditText field(Context context, LinearLayout box, int labelRes, int hintRes, String text) {
        float density = context.getResources().getDisplayMetrics().density;
        TextView label = new TextView(context);
        label.setText(labelRes);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTextColor(ContextCompat.getColor(context, R.color.agent_text_secondary));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            label.setFontVariationSettings("'wght' 600");
        }
        label.setPadding(Math.round(4 * density), Math.round(14 * density), Math.round(4 * density), 0);
        box.addView(label);
        EditText input = new EditText(context);
        input.setSingleLine(true);
        input.setHint(hintRes);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setText(text == null ? "" : text);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return input;
    }

    // ---- building blocks, as in the settings ----

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.setMinimumHeight(dp(56));
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_oc_back);
        back.setBackgroundResource(R.drawable.agent_bg_icon_button);
        back.setPadding(dp(12), dp(12), dp(12), dp(12));
        back.setScaleType(ImageView.ScaleType.FIT_CENTER);
        back.setContentDescription(getString(R.string.agent_content_description_back));
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView title = new TextView(this);
        title.setText(R.string.agent_secrets_title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTextColor(color(R.color.agent_text));
        weight(title, 530);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(8));
        bar.addView(title, lp);
        return bar;
    }

    private TextView note(String text, int top, int bottom) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        view.setTextColor(color(R.color.agent_text_secondary));
        view.setLineSpacing(0, 1.15f);
        view.setPadding(dp(16), top, dp(16), bottom);
        return view;
    }

    private LinearLayout section(String title) {
        TextView header = new TextView(this);
        header.setText(title == null ? "" : title);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.setTextColor(color(R.color.agent_text_secondary));
        weight(header, 600);
        header.setPadding(dp(16), title == null ? dp(8) : dp(22), dp(16), dp(8));
        if (title == null) {
            header.setHeight(dp(16));
        }
        mContent.addView(header);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(color(R.color.agent_grouped_card));
        bg.setCornerRadius(dp(10));
        bg.setStroke(Math.max(1, dp(1) / 2), color(R.color.agent_border));
        card.setBackground(bg);
        card.setClipToOutline(true);
        mContent.addView(card);
        return card;
    }

    private void row(LinearLayout card, String title, String value, boolean chevron, View.OnClickListener click) {
        if (card.getChildCount() > 0) {
            View line = new View(this);
            line.setBackgroundColor(color(R.color.agent_row_divider));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
            lp.setMarginStart(dp(16));
            card.addView(line, lp);
        }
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
        valueView.setMaxLines(3);
        valueView.setEllipsize(TextUtils.TruncateAt.END);
        valueView.setPadding(0, dp(2), 0, 0);
        texts.addView(valueView);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (chevron) {
            ImageView icon = new ImageView(this);
            icon.setImageResource(R.drawable.ic_oc_chevron);
            icon.setImageTintList(ColorStateList.valueOf(color(R.color.agent_text_tertiary)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(16), dp(16));
            lp.setMarginStart(dp(8));
            row.addView(icon, lp);
        }
        card.addView(row);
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
