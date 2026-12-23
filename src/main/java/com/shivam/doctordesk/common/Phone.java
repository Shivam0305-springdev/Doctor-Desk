package com.shivam.doctordesk.common;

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

    /** For logs: ****1234 */
    public static String mask(String raw) {
        String d = digits(raw);
        return d.length() <= 4 ? "****" : "****" + d.substring(d.length() - 4);
    }
}
