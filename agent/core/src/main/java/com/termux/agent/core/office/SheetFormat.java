package com.termux.agent.core.office;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Locale;

/** Spreadsheet cells as Excel shows them: number formats, serial dates, A1 references. */
public final class SheetFormat {

    private SheetFormat() {
    }

    public static int kind(String id, String code) {
        int n;
        try {
            n = Integer.parseInt(id);
        } catch (NumberFormatException e) {
            n = -1;
        }
        if (n >= 14 && n <= 17 || n == 22) return n == 22 ? 3 : 1;
        if (n >= 18 && n <= 21 || n >= 45 && n <= 47) return 2;
        if (n == 9 || n == 10) return 4;
        if (code == null) return 0;
        // Drop quoted text, escapes and [colors]/[conditions] before looking for date letters.
        String c = code.replaceAll("\"[^\"]*\"|\\\\.|\\[[^\\]]*\\]", "").toLowerCase(Locale.ROOT);
        if (c.contains("%")) return 4;
        boolean date = c.matches(".*[dy].*") || c.matches(".*m.*") && !c.matches(".*[hs].*");
        boolean time = c.matches(".*[hs].*");
        return date && time ? 3 : date ? 1 : time ? 2 : 0;
    }

    public static String number(String raw, int kind, boolean date1904) {
        double d;
        try {
            d = Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return raw;
        }
        switch (kind) {
            case 1:
            case 2:
            case 3:
                return date(d, kind, date1904);
            case 4:
                return plain(d * 100) + "%";
            default:
                return plain(d);
        }
    }

    /** At most 10 significant digits, without float noise (0.1+0.2) or exponents. */
    public static String plain(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return String.valueOf(d);
        }
        BigDecimal b = new BigDecimal(d).round(new MathContext(10)).stripTrailingZeros();
        String s = b.toPlainString();
        return s.equals("-0") ? "0" : s;
    }

    /** An Excel serial date (days since 1899-12-30, or 1904-01-01) as ISO text. */
    public static String date(double serial, int kind, boolean date1904) {
        long days = (long) Math.floor(serial);
        long seconds = Math.round((serial - days) * 86400);
        if (seconds >= 86400) {
            days++;
            seconds -= 86400;
        }
        // Days from 1970-01-01.
        long epochDay = days + (date1904 ? -24107 : -25569);
        long[] ymd = civil(epochDay);
        String date = String.format(Locale.ROOT, "%04d-%02d-%02d", ymd[0], ymd[1], ymd[2]);
        String time = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        if (time.endsWith(":00")) time = time.substring(0, 5);
        return kind == 1 ? date : kind == 2 ? time : date + " " + time;
    }

    /** Year, month, day of a day count from 1970-01-01 (Howard Hinnant's algorithm). */
    private static long[] civil(long z) {
        z += 719468;
        long era = (z >= 0 ? z : z - 146096) / 146097;
        long doe = z - era * 146097;
        long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
        long y = yoe + era * 400;
        long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        long mp = (5 * doy + 2) / 153;
        long d = doy - (153 * mp + 2) / 5 + 1;
        long m = mp < 10 ? mp + 3 : mp - 9;
        return new long[]{m <= 2 ? y + 1 : y, m, d};
    }

    /** "B12" to {12, 2}. */
    public static int[] parseRef(String ref) {
        int i = 0, col = 0;
        while (i < ref.length() && Character.isLetter(ref.charAt(i))) {
            col = col * 26 + (Character.toUpperCase(ref.charAt(i)) - 'A' + 1);
            i++;
        }
        if (i == 0 || i == ref.length()) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(ref.substring(i).replace("$", "")), col};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String column(int c) {
        StringBuilder sb = new StringBuilder();
        while (c > 0) {
            c--;
            sb.insert(0, (char) ('A' + c % 26));
            c /= 26;
        }
        return sb.toString();
    }
}
