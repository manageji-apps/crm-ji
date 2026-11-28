package com.crmji.ai;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes obvious personal data from free text before it is sent to a hosted model (SRS 9.2, 12). It catches e-mail addresses, phone and
 * card-like numbers. It cannot find names or addresses written in prose, so the tenant switch and the "local model" option remain the real controls.
 */
public final class Redactor {
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w.])\\+?\\d[\\d\\s().-]{6,}\\d(?![\\w])");
    public record Result(String text, int count) {}
    private Redactor() {}

    public static Result apply(String in) {
        if (in == null) return new Result("", 0);
        int[] n = {0};
        String s = replace(EMAIL, in, "[email removed]", n);
        s = replace(NUMBER, s, "[number removed]", n);
        return new Result(s, n[0]);
    }
    private static String replace(Pattern p, String in, String with, int[] n) {
        Matcher m = p.matcher(in);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            if (m.group().matches("\\d{4}-\\d{2}-\\d{2}")) { m.appendReplacement(sb, Matcher.quoteReplacement(m.group())); continue; }   // a date is not a phone number
            n[0]++; m.appendReplacement(sb, Matcher.quoteReplacement(with));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
