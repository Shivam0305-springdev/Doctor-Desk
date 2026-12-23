package com.shivam.doctordesk.conversation;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.Month;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses a date typed by the patient. Day comes before month (Indian style); a missing year means the next
 * occurrence of that day. Accepted: 25/12, 25-12-2026, 25.12.26, 25 Dec, 25th December 2026, Dec 25,
 * today, tomorrow, aaj, kal. Range checks (booking horizon) are done by the caller.
 */
final class DateInput {

    private static final Pattern NUMERIC =
            Pattern.compile("(\\d{1,2})[/.-](\\d{1,2})(?:[/.-](\\d{4}|\\d{2}))?");
    private static final Pattern DAY_MONTH =
            Pattern.compile("(\\d{1,2})(?:st|nd|rd|th)?\\s*(?:of\\s+)?([a-z]+)(?:,?\\s+(\\d{4}))?");
    private static final Pattern MONTH_DAY =
            Pattern.compile("([a-z]+)\\s+(\\d{1,2})(?:st|nd|rd|th)?(?:,?\\s+(\\d{4}))?");

    private DateInput() {
    }

    static Optional<LocalDate> parse(String input, LocalDate today) {
        if (input == null) {
            return Optional.empty();
        }
        String s = input.trim().toLowerCase(Locale.ROOT).replaceAll("[.!?]+$", "").replaceAll("\\s+", " ");
        switch (s) {
            case "today", "aaj" -> {
                return Optional.of(today);
            }
            case "tomorrow", "kal" -> {
                return Optional.of(today.plusDays(1));
            }
            default -> {
                // Not a relative word; try the explicit formats below
            }
        }

        Matcher numeric = NUMERIC.matcher(s);
        if (numeric.matches()) {
            return build(today, numeric.group(1), Integer.parseInt(numeric.group(2)), numeric.group(3));
        }
        Matcher dm = DAY_MONTH.matcher(s);
        if (dm.matches()) {
            return month(dm.group(2)).flatMap(month -> build(today, dm.group(1), month, dm.group(3)));
        }
        Matcher md = MONTH_DAY.matcher(s);
        if (md.matches()) {
            return month(md.group(1)).flatMap(month -> build(today, md.group(2), month, md.group(3)));
        }
        return Optional.empty();
    }

    private static Optional<LocalDate> build(LocalDate today, String day, int month, String year) {
        try {
            int d = Integer.parseInt(day);
            if (year != null) {
                int y = Integer.parseInt(year);
                return Optional.of(LocalDate.of(year.length() == 2 ? 2000 + y : y, month, d));
            }
            LocalDate candidate = LocalDate.of(today.getYear(), month, d);
            return Optional.of(candidate.isBefore(today) ? candidate.plusYears(1) : candidate);
        } catch (DateTimeException e) {
            return Optional.empty(); // e.g. 31/02 or month 13
        }
    }

    private static Optional<Integer> month(String word) {
        for (Month m : Month.values()) {
            String full = m.name().toLowerCase(Locale.ROOT);
            if (word.equals(full) || word.equals(full.substring(0, 3))
                    || (m == Month.SEPTEMBER && word.equals("sept"))) {
                return Optional.of(m.getValue());
            }
        }
        return Optional.empty();
    }
}
