package com.termux.app.activities;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.termux.R;

/** The grouped-list look of the agent settings, for its sub-screens. */
final class AgentSettingsUi {

    private final Activity a;
    /** Where sections go. */
    final LinearLayout content;

    /** Sets the activity's content: a top bar with a back arrow, and a scrolling column. */
    AgentSettingsUi(Activity activity, int titleRes) {
        a = activity;
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(R.color.agent_grouped_canvas));

        LinearLayout bar = new LinearLayout(a);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.setMinimumHeight(dp(56));
        ImageButton back = new ImageButton(a);
        back.setImageResource(R.drawable.ic_oc_back);
        back.setBackgroundResource(R.drawable.agent_bg_icon_button);
        back.setPadding(dp(12), dp(12), dp(12), dp(12));
        back.setScaleType(ImageView.ScaleType.FIT_CENTER);
        back.setContentDescription(a.getString(R.string.agent_content_description_back));
        back.setOnClickListener(v -> a.finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView title = new TextView(a);
        title.setText(titleRes);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTextColor(color(R.color.agent_text));
        weight(title, 530);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(8));
        bar.addView(title, lp);
        root.addView(bar);

        ScrollView scroll = new ScrollView(a);
        content = new LinearLayout(a);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), 0, dp(16), dp(32));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        a.setContentView(root);
    }

    /** A paragraph of explanation. */
    TextView note(String text) {
        TextView view = new TextView(a);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        view.setTextColor(color(R.color.agent_text_secondary));
        view.setLineSpacing(0, 1.15f);
        view.setPadding(dp(16), dp(10), dp(16), dp(2));
        content.addView(view);
        return view;
    }

    /** A titled card; rows go into what is returned. */
    LinearLayout section(String title) {
        TextView header = new TextView(a);
        header.setText(title == null ? "" : title);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.setTextColor(color(R.color.agent_text_secondary));
        weight(header, 600);
        header.setPadding(dp(16), dp(22), dp(16), dp(8));
        if (title == null) {
            header.setHeight(dp(16));
        }
        content.addView(header);

        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(color(R.color.agent_grouped_card));
        bg.setCornerRadius(dp(10));
        bg.setStroke(Math.max(1, dp(1) / 2), color(R.color.agent_border));
        card.setBackground(bg);
        card.setClipToOutline(true);
        content.addView(card);
        return card;
    }

    /** A row with a title and smaller text under it. */
    LinearLayout row(LinearLayout card, String title, String value, boolean chevron, View.OnClickListener click) {
        if (card.getChildCount() > 0) {
            View line = new View(a);
            line.setBackgroundColor(color(R.color.agent_row_divider));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
            lp.setMarginStart(dp(16));
            card.addView(line, lp);
        }
        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(16), dp(10), dp(12), dp(10));
        if (click != null) {
            row.setBackgroundResource(R.drawable.agent_bg_row);
            row.setOnClickListener(click);
        }
        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView titleView = new TextView(a);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setTextColor(color(R.color.agent_text));
        titleView.setMaxLines(6);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(titleView);
        if (!TextUtils.isEmpty(value)) {
            TextView valueView = new TextView(a);
            valueView.setText(value);
            valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            valueView.setTextColor(color(R.color.agent_text_secondary));
            valueView.setMaxLines(4);
            valueView.setEllipsize(TextUtils.TruncateAt.END);
            valueView.setPadding(0, dp(2), 0, 0);
            texts.addView(valueView);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (chevron) {
            ImageView icon = new ImageView(a);
            icon.setImageResource(R.drawable.ic_oc_chevron);
            icon.setImageTintList(ColorStateList.valueOf(color(R.color.agent_text_tertiary)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(16), dp(16));
            lp.setMarginStart(dp(8));
            row.addView(icon, lp);
        }
        card.addView(row);
        return row;
    }

    /** A small label over a field in a dialog. */
    TextView label(int textRes) {
        TextView label = new TextView(a);
        label.setText(textRes);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTextColor(color(R.color.agent_text_secondary));
        weight(label, 600);
        label.setPadding(dp(4), dp(14), dp(4), 0);
        return label;
    }

    void weight(TextView view, int weight) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            view.setFontVariationSettings("'wght' " + weight);
        }
    }

    int color(int res) {
        return ContextCompat.getColor(a, res);
    }

    int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, a.getResources().getDisplayMetrics()));
    }
}
