package com.termux.app.openui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.termux.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Bar, line and pie charts drawn on a Canvas. Colors come from the validated categorical palette
 * (agent_series_1..8, in fixed order, stepped separately for light and dark). Marks follow the
 * data-viz specs: thin bars with 4dp rounded data ends on a zero baseline, 2dp lines, a 2dp
 * surface gap between adjacent fills, recessive grid. Identity is never color alone: two or more
 * series get a legend, and tapping a bar, point or slice shows its values in text under the chart.
 */
final class OpenUiCharts {

    static final int MAX_SERIES = 8;

    static final class Series {
        final String name;
        final double[] values;

        Series(String name, double[] values) {
            this.name = name;
            this.values = values;
        }
    }

    private OpenUiCharts() {
    }

    // ------------------------------------------------------------------ data

    static List<String> labels(Object arg) {
        List<String> out = new ArrayList<>();
        if (arg instanceof List) {
            for (Object o : (List<?>) arg) {
                out.add(OpenUiEval.toText(o));
            }
        }
        return out;
    }

    /** number[] (one series), Series[] or number[][]. */
    static List<Series> series(Object arg) {
        List<Series> out = new ArrayList<>();
        if (!(arg instanceof List)) {
            return out;
        }
        List<?> list = (List<?>) arg;
        boolean numbers = true;
        for (Object o : list) {
            numbers &= o == null || o instanceof Double || o instanceof String;
        }
        if (numbers) {
            out.add(new Series(null, values(list)));
            return out;
        }
        int i = 1;
        for (Object o : list) {
            if (o instanceof OpenUiEval.UiNode) {
                OpenUiEval.UiNode node = (OpenUiEval.UiNode) o;
                String name = node.string("name");
                out.add(new Series(TextUtils.isEmpty(name) ? "Series " + i : name, values(node.arg("values"))));
            } else if (o instanceof List) {
                out.add(new Series("Series " + i, values(o)));
            }
            i++;
        }
        return out;
    }

    static double[] values(Object arg) {
        if (!(arg instanceof List)) {
            return new double[0];
        }
        List<?> list = (List<?>) arg;
        double[] out = new double[list.size()];
        for (int i = 0; i < out.length; i++) {
            Object o = list.get(i);
            out[i] = o == null ? Double.NaN : OpenUiEval.number(o);
        }
        return out;
    }

    // ------------------------------------------------------------------ public builders

    static View bar(Context c, List<String> labels, List<Series> series, boolean horizontal) {
        Chart chart = new Chart(c);
        BarView view = new BarView(c, labels, trim(series), horizontal, chart);
        return chart.build(view, legend(series));
    }

    static View line(Context c, List<String> labels, List<Series> series) {
        Chart chart = new Chart(c);
        LineView view = new LineView(c, labels, trim(series), chart);
        return chart.build(view, legend(series));
    }

    static View pie(Context c, List<String> labels, double[] values, boolean donut) {
        // Fold everything past the 7th slice into "Other": a 9th hue is never generated.
        List<String> names = new ArrayList<>();
        List<Double> vals = new ArrayList<>();
        double other = 0;
        int n = Math.min(labels.size(), values.length);
        for (int i = 0; i < n; i++) {
            double v = values[i];
            if (Double.isNaN(v) || v <= 0) {
                continue;
            }
            if (names.size() < MAX_SERIES - 1 || n <= MAX_SERIES) {
                names.add(labels.get(i));
                vals.add(v);
            } else {
                other += v;
            }
        }
        if (other > 0) {
            names.add("Other");
            vals.add(other);
        }
        double[] v = new double[vals.size()];
        double total = 0;
        for (int i = 0; i < v.length; i++) {
            v[i] = vals.get(i);
            total += v[i];
        }
        Chart chart = new Chart(c);
        PieView view = new PieView(c, names, v, total, donut, chart);
        // The legend carries each slice's value and share, so the slices need no labels.
        List<String> legend = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            legend.add(names.get(i) + "  ·  " + OpenUiEval.toText(v[i]) + "  ·  " + percent(v[i], total));
        }
        return chart.build(view, legend);
    }

    private static List<Series> trim(List<Series> series) {
        return series.size() <= MAX_SERIES ? series : series.subList(0, MAX_SERIES);
    }

    /** Legend entries: only for two or more series (one series is named by the title). */
    private static List<String> legend(List<Series> series) {
        List<String> out = new ArrayList<>();
        if (series.size() < 2) {
            return out;
        }
        for (Series s : trim(series)) {
            out.add(s.name);
        }
        return out;
    }

    static String percent(double v, double total) {
        if (total <= 0) {
            return "";
        }
        double p = v * 100 / total;
        return (p < 10 ? String.format(Locale.ROOT, "%.1f", p) : String.valueOf(Math.round(p))) + "%";
    }

    /** Compact axis numbers: 1200 -> 1.2k, 3500000 -> 3.5M. */
    static String compact(double v) {
        double a = Math.abs(v);
        if (a >= 1e9) {
            return trimZero(v / 1e9) + "B";
        }
        if (a >= 1e6) {
            return trimZero(v / 1e6) + "M";
        }
        if (a >= 1e4) {
            return trimZero(v / 1e3) + "k";
        }
        return OpenUiEval.toText(v);
    }

    private static String trimZero(double v) {
        String s = String.format(Locale.ROOT, "%.1f", v);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** "Nice" axis ticks from 0 (or the minimum, if negative) to the maximum. */
    static double[] ticks(double min, double max) {
        min = Math.min(0, min);
        max = Math.max(0, max);
        if (max == min) {
            max = min + 1;
        }
        double raw = (max - min) / 4;
        double mag = Math.pow(10, Math.floor(Math.log10(raw)));
        double step = mag;
        for (double m : new double[]{1, 2, 2.5, 5, 10}) {
            if (raw <= m * mag) {
                step = m * mag;
                break;
            }
        }
        double lo = Math.floor(min / step) * step;
        double hi = Math.ceil(max / step) * step;
        int count = (int) Math.round((hi - lo) / step) + 1;
        double[] out = new double[count];
        for (int i = 0; i < count; i++) {
            out[i] = lo + i * step;
        }
        return out;
    }

    // ------------------------------------------------------------------ chart frame

    /** Holds the chart, its legend and the tap readout. */
    private static final class Chart {
        final Context c;
        final int[] palette;
        final int text;
        final int textSecondary;
        final int grid;
        final int baseline;
        final int surface;
        TextView readout;

        Chart(Context c) {
            this.c = c;
            palette = new int[MAX_SERIES];
            int[] ids = {R.color.agent_series_1, R.color.agent_series_2, R.color.agent_series_3, R.color.agent_series_4,
                    R.color.agent_series_5, R.color.agent_series_6, R.color.agent_series_7, R.color.agent_series_8};
            for (int i = 0; i < ids.length; i++) {
                palette[i] = ContextCompat.getColor(c, ids[i]);
            }
            text = ContextCompat.getColor(c, R.color.agent_text);
            textSecondary = ContextCompat.getColor(c, R.color.agent_text_secondary);
            grid = ContextCompat.getColor(c, R.color.agent_border);
            baseline = ContextCompat.getColor(c, R.color.agent_border_strong);
            surface = ContextCompat.getColor(c, R.color.agent_background);
        }

        int dp(float v) {
            return Math.round(v * c.getResources().getDisplayMetrics().density);
        }

        float sp(float v) {
            return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, c.getResources().getDisplayMetrics());
        }

        View build(View plot, List<String> legend) {
            LinearLayout box = new LinearLayout(c);
            box.setOrientation(LinearLayout.VERTICAL);
            box.addView(plot);
            if (!legend.isEmpty()) {
                OpenUiView.FlowLayout row = new OpenUiView.FlowLayout(c, dp(12), dp(4), false);
                for (int i = 0; i < legend.size(); i++) {
                    row.addView(legendItem(legend.get(i), palette[i % MAX_SERIES]));
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(8);
                box.addView(row, lp);
            }
            readout = new TextView(c);
            readout.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            readout.setTextColor(text);
            readout.setVisibility(View.GONE);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            box.addView(readout, lp);
            return box;
        }

        private View legendItem(String label, int color) {
            TextView t = new TextView(c);
            t.setText(label);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            t.setTextColor(textSecondary);
            t.setGravity(Gravity.CENTER_VERTICAL);
            android.graphics.drawable.GradientDrawable swatch = new android.graphics.drawable.GradientDrawable();
            swatch.setColor(color);
            swatch.setCornerRadius(dp(2));
            swatch.setSize(dp(10), dp(10));
            t.setCompoundDrawablesRelativeWithIntrinsicBounds(swatch, null, null, null);
            t.setCompoundDrawablePadding(dp(6));
            return t;
        }

        void show(String text) {
            if (readout == null) {
                return;
            }
            readout.setText(text);
            readout.setVisibility(text == null ? View.GONE : View.VISIBLE);
        }
    }

    // ------------------------------------------------------------------ axes base

    /** Shared plot logic for bar and line charts: value axis with nice ticks and a zero baseline. */
    private abstract static class AxisView extends View {
        final Chart chart;
        final List<String> labels;
        final List<Series> series;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final double[] ticks;
        int selected = -1;

        AxisView(Context c, List<String> labels, List<Series> series, Chart chart) {
            super(c);
            this.chart = chart;
            this.series = series;
            int n = labels.size();
            for (Series s : series) {
                n = Math.max(n, s.values.length);
            }
            List<String> padded = new ArrayList<>(labels);
            while (padded.size() < n) {
                padded.add(String.valueOf(padded.size() + 1));
            }
            this.labels = padded;
            double min = 0, max = 0;
            for (Series s : series) {
                for (double v : s.values) {
                    if (!Double.isNaN(v)) {
                        min = Math.min(min, v);
                        max = Math.max(max, v);
                    }
                }
            }
            ticks = OpenUiCharts.ticks(min, max);
            textPaint.setTextSize(chart.sp(11));
            textPaint.setColor(chart.textSecondary);
            setContentDescription(describe());
        }

        int count() {
            return labels.size();
        }

        double lo() {
            return ticks[0];
        }

        double hi() {
            return ticks[ticks.length - 1];
        }

        String describe() {
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < count(); i++) {
                s.append(readout(i)).append(". ");
            }
            return s.toString();
        }

        String readout(int i) {
            StringBuilder s = new StringBuilder(labels.get(i));
            for (Series ser : series) {
                double v = i < ser.values.length ? ser.values[i] : Double.NaN;
                s.append("  ·  ");
                if (ser.name != null) {
                    s.append(ser.name).append(' ');
                }
                s.append(Double.isNaN(v) ? "–" : OpenUiEval.toText(v));
            }
            return s.toString();
        }

        void select(int index) {
            selected = index == selected ? -1 : index;
            chart.show(selected < 0 ? null : readout(selected));
            invalidate();
        }

        float tickLabelWidth() {
            float w = 0;
            for (double t : ticks) {
                w = Math.max(w, textPaint.measureText(compact(t)));
            }
            return w;
        }
    }

    // ------------------------------------------------------------------ bars

    @SuppressLint("ViewConstructor")
    private static final class BarView extends AxisView {
        final boolean horizontal;
        final RectF rect = new RectF();
        final Path path = new Path();

        BarView(Context c, List<String> labels, List<Series> series, boolean horizontal, Chart chart) {
            super(c, labels, series, chart);
            this.horizontal = horizontal;
        }

        int rowHeight() {
            return chart.dp(Math.max(16, 10 * series.size() + 2 * (series.size() - 1))) + chart.dp(10);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec);
            int h = horizontal ? rowHeight() * count() + chart.dp(4) : chart.dp(200);
            setMeasuredDimension(w, h);
        }

        boolean directLabels() {
            return series.size() == 1 && count() <= 12;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (horizontal) {
                drawHorizontal(canvas);
            } else {
                drawVertical(canvas);
            }
        }

        private void drawVertical(Canvas canvas) {
            float left = tickLabelWidth() + chart.dp(6);
            float top = chart.dp(directLabels() ? 16 : 6);
            float bottom = getHeight() - chart.dp(20);
            float right = getWidth();
            float plotH = bottom - top;
            // Recessive grid.
            paint.setStrokeWidth(1);
            textPaint.setTextAlign(Paint.Align.RIGHT);
            for (double t : ticks) {
                float y = (float) (bottom - (t - lo()) / (hi() - lo()) * plotH);
                paint.setColor(t == 0 ? chart.baseline : chart.grid);
                canvas.drawLine(left, y, right, y, paint);
                canvas.drawText(compact(t), left - chart.dp(6), y + textPaint.getTextSize() / 3, textPaint);
            }
            float zero = (float) (bottom - (0 - lo()) / (hi() - lo()) * plotH);
            int n = count();
            int m = Math.max(1, series.size());
            float slot = (right - left) / Math.max(1, n);
            float gap = chart.dp(2);
            float barW = Math.max(chart.dp(2), Math.min(chart.dp(24), (slot * 0.72f - gap * (m - 1)) / m));
            float groupW = barW * m + gap * (m - 1);
            // X labels: thin them out when they would collide.
            textPaint.setTextAlign(Paint.Align.CENTER);
            float maxLabel = 0;
            for (String l : labels) {
                maxLabel = Math.max(maxLabel, textPaint.measureText(l));
            }
            int every = Math.max(1, (int) Math.ceil((Math.min(maxLabel, chart.dp(80)) + chart.dp(6)) / slot));
            for (int i = 0; i < n; i++) {
                float cx = left + slot * (i + 0.5f);
                float x0 = cx - groupW / 2;
                for (int s = 0; s < m && s < series.size(); s++) {
                    double v = i < series.get(s).values.length ? series.get(s).values[i] : Double.NaN;
                    if (Double.isNaN(v)) {
                        continue;
                    }
                    float y = (float) (bottom - (v - lo()) / (hi() - lo()) * plotH);
                    paint.setColor(chart.palette[s % MAX_SERIES]);
                    paint.setAlpha(selected < 0 || selected == i ? 255 : 90);
                    float bx = x0 + s * (barW + gap);
                    roundedBar(canvas, bx, Math.min(y, zero), bx + barW, Math.max(y, zero), v >= 0, false);
                    if (directLabels()) {
                        textPaint.setColor(chart.text);
                        String label = compact(v);
                        canvas.drawText(label, bx + barW / 2, v >= 0 ? y - chart.dp(4) : y + textPaint.getTextSize() + chart.dp(2), textPaint);
                        textPaint.setColor(chart.textSecondary);
                    }
                }
                if (i % every == 0) {
                    String l = TextUtils.ellipsize(labels.get(i), new android.text.TextPaint(textPaint),
                            Math.max(slot * every - chart.dp(4), chart.dp(16)), TextUtils.TruncateAt.END).toString();
                    canvas.drawText(l, cx, getHeight() - chart.dp(5), textPaint);
                }
            }
        }

        private void drawHorizontal(Canvas canvas) {
            int n = count();
            int m = Math.max(1, series.size());
            float labelW = 0;
            for (String l : labels) {
                labelW = Math.max(labelW, textPaint.measureText(l));
            }
            labelW = Math.min(labelW, getWidth() * 0.35f);
            float left = labelW + chart.dp(8);
            float valueW = 0;
            for (Series s : series) {
                for (double v : s.values) {
                    if (!Double.isNaN(v)) {
                        valueW = Math.max(valueW, textPaint.measureText(compact(v)));
                    }
                }
            }
            float right = getWidth() - valueW - chart.dp(6);
            float plotW = right - left;
            float zero = (float) (left + (0 - lo()) / (hi() - lo()) * plotW);
            paint.setColor(chart.baseline);
            paint.setStrokeWidth(1);
            canvas.drawLine(zero, 0, zero, getHeight(), paint);
            float barH = chart.dp(10);
            float gap = chart.dp(2);
            int rowH = rowHeight();
            for (int i = 0; i < n; i++) {
                float rowTop = i * rowH + chart.dp(5);
                textPaint.setTextAlign(Paint.Align.LEFT);
                textPaint.setColor(chart.textSecondary);
                String l = TextUtils.ellipsize(labels.get(i), new android.text.TextPaint(textPaint), labelW,
                        TextUtils.TruncateAt.END).toString();
                float groupH = m * barH + (m - 1) * gap;
                canvas.drawText(l, 0, rowTop + groupH / 2 + textPaint.getTextSize() / 3, textPaint);
                for (int s = 0; s < m && s < series.size(); s++) {
                    double v = i < series.get(s).values.length ? series.get(s).values[i] : Double.NaN;
                    if (Double.isNaN(v)) {
                        continue;
                    }
                    float x = (float) (left + (v - lo()) / (hi() - lo()) * plotW);
                    float by = rowTop + s * (barH + gap);
                    paint.setColor(chart.palette[s % MAX_SERIES]);
                    paint.setAlpha(selected < 0 || selected == i ? 255 : 90);
                    roundedBar(canvas, Math.min(x, zero), by, Math.max(x, zero), by + barH, v >= 0, true);
                    textPaint.setColor(chart.text);
                    textPaint.setTextAlign(Paint.Align.LEFT);
                    canvas.drawText(compact(v), Math.max(x, zero) + chart.dp(4), by + barH / 2 + textPaint.getTextSize() / 3, textPaint);
                }
            }
        }

        /** A bar with 4dp rounded corners at its data end only, square at the baseline. */
        private void roundedBar(Canvas canvas, float l, float t, float r, float b, boolean positive, boolean horiz) {
            float rad = Math.min(chart.dp(4), Math.min(r - l, b - t) / 2);
            float[] radii;
            if (horiz) {
                radii = positive ? new float[]{0, 0, rad, rad, rad, rad, 0, 0} : new float[]{rad, rad, 0, 0, 0, 0, rad, rad};
            } else {
                radii = positive ? new float[]{rad, rad, rad, rad, 0, 0, 0, 0} : new float[]{0, 0, 0, 0, rad, rad, rad, rad};
            }
            rect.set(l, t, r, b);
            path.reset();
            path.addRoundRect(rect, radii, Path.Direction.CW);
            canvas.drawPath(path, paint);
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                return true;
            }
            if (e.getAction() == MotionEvent.ACTION_UP) {
                int n = count();
                int i;
                if (horizontal) {
                    i = (int) (e.getY() / rowHeight());
                } else {
                    float left = tickLabelWidth() + chart.dp(6);
                    i = (int) ((e.getX() - left) / ((getWidth() - left) / Math.max(1, n)));
                }
                if (i >= 0 && i < n) {
                    select(i);
                }
                performClick();
            }
            return true;
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }

    // ------------------------------------------------------------------ lines

    @SuppressLint("ViewConstructor")
    private static final class LineView extends AxisView {
        final Path path = new Path();

        LineView(Context c, List<String> labels, List<Series> series, Chart chart) {
            super(c, labels, series, chart);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthSpec), chart.dp(200));
        }

        float left() {
            return tickLabelWidth() + chart.dp(6);
        }

        float x(int i) {
            int n = count();
            float left = left() + chart.dp(6);
            float right = getWidth() - chart.dp(series.size() == 1 ? 28 : 8);
            return n <= 1 ? (left + right) / 2 : left + (right - left) * i / (n - 1);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float left = left();
            float top = chart.dp(10);
            float bottom = getHeight() - chart.dp(20);
            float plotH = bottom - top;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1);
            textPaint.setTextAlign(Paint.Align.RIGHT);
            textPaint.setColor(chart.textSecondary);
            for (double t : ticks) {
                float y = (float) (bottom - (t - lo()) / (hi() - lo()) * plotH);
                paint.setColor(t == 0 ? chart.baseline : chart.grid);
                canvas.drawLine(left, y, getWidth(), y, paint);
                canvas.drawText(compact(t), left - chart.dp(6), y + textPaint.getTextSize() / 3, textPaint);
            }
            int n = count();
            // X labels: first, last and evenly spaced ones that fit.
            textPaint.setTextAlign(Paint.Align.CENTER);
            float maxLabel = 0;
            for (String l : labels) {
                maxLabel = Math.max(maxLabel, textPaint.measureText(l));
            }
            float slot = n <= 1 ? getWidth() : (x(1) - x(0));
            int every = Math.max(1, (int) Math.ceil((Math.min(maxLabel, chart.dp(80)) + chart.dp(8)) / Math.max(1, slot)));
            for (int i = 0; i < n; i += every) {
                canvas.drawText(labels.get(i), x(i), getHeight() - chart.dp(5), textPaint);
            }
            if (selected >= 0) {
                paint.setColor(chart.baseline);
                canvas.drawLine(x(selected), top, x(selected), bottom, paint);
            }
            paint.setStrokeWidth(chart.dp(2));
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int s = 0; s < series.size(); s++) {
                double[] v = series.get(s).values;
                path.reset();
                boolean pen = false;
                for (int i = 0; i < v.length && i < n; i++) {
                    if (Double.isNaN(v[i])) {
                        pen = false; // A gap in the data is a gap in the line.
                        continue;
                    }
                    float y = (float) (bottom - (v[i] - lo()) / (hi() - lo()) * plotH);
                    if (pen) {
                        path.lineTo(x(i), y);
                    } else {
                        path.moveTo(x(i), y);
                        pen = true;
                    }
                }
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(chart.palette[s % MAX_SERIES]);
                canvas.drawPath(path, paint);
                // Markers: the selected point; for one series also its last value, labeled.
                int last = -1;
                for (int i = Math.min(v.length, n) - 1; i >= 0; i--) {
                    if (!Double.isNaN(v[i])) {
                        last = i;
                        break;
                    }
                }
                if (selected >= 0 && selected < v.length && !Double.isNaN(v[selected])) {
                    marker(canvas, x(selected), (float) (bottom - (v[selected] - lo()) / (hi() - lo()) * plotH), s);
                }
                if (series.size() == 1 && last >= 0) {
                    float y = (float) (bottom - (v[last] - lo()) / (hi() - lo()) * plotH);
                    marker(canvas, x(last), y, s);
                    textPaint.setTextAlign(Paint.Align.CENTER);
                    textPaint.setColor(chart.text);
                    canvas.drawText(compact(v[last]), x(last), y - chart.dp(8), textPaint);
                    textPaint.setColor(chart.textSecondary);
                }
            }
        }

        /** 8dp marker with a 2dp surface ring so it stands off the line. */
        private void marker(Canvas canvas, float x, float y, int s) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(chart.surface);
            canvas.drawCircle(x, y, chart.dp(6), paint);
            paint.setColor(chart.palette[s % MAX_SERIES]);
            canvas.drawCircle(x, y, chart.dp(4), paint);
            paint.setStyle(Paint.Style.STROKE);
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                return true;
            }
            if (e.getAction() == MotionEvent.ACTION_UP) {
                int best = -1;
                float bestD = Float.MAX_VALUE;
                for (int i = 0; i < count(); i++) {
                    float d = Math.abs(x(i) - e.getX());
                    if (d < bestD) {
                        bestD = d;
                        best = i;
                    }
                }
                if (best >= 0) {
                    select(best);
                }
                performClick();
            }
            return true;
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }

    // ------------------------------------------------------------------ pie

    @SuppressLint("ViewConstructor")
    private static final class PieView extends View {
        final Chart chart;
        final List<String> labels;
        final double[] values;
        final double total;
        final boolean donut;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF oval = new RectF();
        int selected = -1;

        PieView(Context c, List<String> labels, double[] values, double total, boolean donut, Chart chart) {
            super(c);
            this.chart = chart;
            this.labels = labels;
            this.values = values;
            this.total = total;
            this.donut = donut;
            StringBuilder d = new StringBuilder();
            for (int i = 0; i < values.length; i++) {
                d.append(labels.get(i)).append(' ').append(percent(values[i], total)).append(". ");
            }
            setContentDescription(d.toString());
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthSpec), chart.dp(180));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (total <= 0) {
                return;
            }
            float size = Math.min(getWidth(), getHeight()) - chart.dp(8);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            oval.set(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2);
            float start = -90;
            for (int i = 0; i < values.length; i++) {
                float sweep = (float) (values[i] / total * 360);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(chart.palette[i % MAX_SERIES]);
                paint.setAlpha(selected < 0 || selected == i ? 255 : 90);
                canvas.drawArc(oval, start, sweep, true, paint);
                start += sweep;
            }
            // 2dp surface gap between slices.
            if (values.length > 1) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(chart.dp(2));
                paint.setColor(chart.surface);
                start = -90;
                for (double v : values) {
                    double a = Math.toRadians(start);
                    canvas.drawLine(cx, cy, (float) (cx + Math.cos(a) * size / 2), (float) (cy + Math.sin(a) * size / 2), paint);
                    start += (float) (v / total * 360);
                }
            }
            if (donut) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(chart.surface);
                canvas.drawCircle(cx, cy, size * 0.31f, paint);
                Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
                t.setTextAlign(Paint.Align.CENTER);
                t.setColor(chart.text);
                t.setTextSize(chart.sp(18));
                t.setFakeBoldText(true);
                String big = selected >= 0 ? percent(values[selected], total) : compact(total);
                canvas.drawText(big, cx, cy + chart.sp(4), t);
                t.setFakeBoldText(false);
                t.setTextSize(chart.sp(11));
                t.setColor(chart.textSecondary);
                String small = selected >= 0 ? labels.get(selected) : "Total";
                small = TextUtils.ellipsize(small, new android.text.TextPaint(t), size * 0.55f, TextUtils.TruncateAt.END).toString();
                canvas.drawText(small, cx, cy + chart.sp(20), t);
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                return true;
            }
            if (e.getAction() == MotionEvent.ACTION_UP && total > 0) {
                double dx = e.getX() - getWidth() / 2.0;
                double dy = e.getY() - getHeight() / 2.0;
                double angle = (Math.toDegrees(Math.atan2(dy, dx)) + 90 + 360) % 360;
                double acc = 0;
                int hit = -1;
                for (int i = 0; i < values.length; i++) {
                    acc += values[i] / total * 360;
                    if (angle <= acc) {
                        hit = i;
                        break;
                    }
                }
                selected = hit == selected ? -1 : hit;
                chart.show(selected < 0 ? null : labels.get(selected) + "  ·  " + OpenUiEval.toText(values[selected])
                        + "  ·  " + percent(values[selected], total));
                invalidate();
                performClick();
            }
            return true;
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }
}
