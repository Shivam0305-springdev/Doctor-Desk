package com.shivam.doctordesk.common;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class Fmt {

    public static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    public static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
    public static final DateTimeFormatter DAY_DATE = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH);
    public static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    private Fmt() {
    }

    /** "10:00 AM - 11:00 AM" */
    public static String window(LocalTime start, LocalTime end) {
        return start.format(TIME) + " - " + end.format(TIME);
    }
}
