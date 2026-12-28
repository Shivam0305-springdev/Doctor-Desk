package com.shivam.doctordesk.common;

import java.util.List;

public final class Phone {

    private Phone() {
    }

    /** "919883146865" -> "+919883146865" */
    public static String e164(String raw) {
        String d = digits(raw);
        return d.isEmpty() ? "" : "+" + d;
    }

    /** Meta "to" field format: digits only. */
    public static String digits(String raw) {
        return raw == null ? "" : raw.replaceAll("\\D", "");
    }

    /**
     * Canonical E.164 for duplicate detection and opt-out matching
     * (issue #38): an Indian 10-digit number gains {@code +91}, a leading
     * trunk {@code 0} is dropped, anything else keeps its digits behind
     * {@code +}. So {@code 9883146865}, {@code 09883146865},
     * {@code 919883146865} and {@code +91 98831 46865} are one patient.
     */
    public static String canonical(String raw) {
        String d = digits(raw);
        if (d.length() == 10) {
            return "+91" + d;
        }
        if (d.length() == 11 && d.startsWith("0")) {
            return "+91" + d.substring(1);
        }
        return d.isEmpty() ? "" : "+" + d;
    }

    /**
     * The stored spellings one canonical number may appear in
     * ({@code +9198…}, {@code 9198…}, {@code 098…}, {@code 98…}), always
     * four entries (repeats allowed) so SQL can bind a fixed IN list.
     * Non-Indian numbers only ever match their canonical/digits forms.
     */
    public static List<String> variants(String raw) {
        String canonical = canonical(raw);
        String d = digits(canonical);
        if (d.length() == 12 && d.startsWith("91")) {
            String national = d.substring(2);
            return List.of(canonical, d, "0" + national, national);
        }
        return List.of(canonical, d, canonical, d);
    }

    /** For logs: ****1234 */
    public static String mask(String raw) {
        String d = digits(raw);
        return d.length() <= 4 ? "****" : "****" + d.substring(d.length() - 4);
    }
}
