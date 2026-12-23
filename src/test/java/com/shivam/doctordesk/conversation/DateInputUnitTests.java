package com.shivam.doctordesk.conversation;

import java.time.LocalDate;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class DateInputUnitTests {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 23);

    @ParameterizedTest(name = "\"{0}\" -> {1}")
    @CsvSource(delimiter = '|', value = {
            "today            | 2026-12-23",
            "Aaj              | 2026-12-23",
            "tomorrow         | 2026-12-24",
            "kal              | 2026-12-24",
            "25/12            | 2026-12-25",
            "25-12            | 2026-12-25",
            "25.12            | 2026-12-25",
            "25/12/2026       | 2026-12-25",
            "25-12-2026       | 2026-12-25",
            "25.12.2026       | 2026-12-25",
            "25/12/26         | 2026-12-25",
            "5/1              | 2027-01-05",
            "25 dec           | 2026-12-25",
            "25 December      | 2026-12-25",
            "25th Dec         | 2026-12-25",
            "25th of december | 2026-12-25",
            "25dec            | 2026-12-25",
            "Dec 25           | 2026-12-25",
            "December 25, 2026| 2026-12-25",
            "3 jan 2027       | 2027-01-03",
            "15 sept          | 2027-09-15",
            "  25/12!         | 2026-12-25",
            "23/12            | 2026-12-23",
            "22/12            | 2027-12-22",
            "22/12/2026       | 2026-12-22",
    })
    void parsesSupportedFormats(String input, LocalDate expected) {
        assertThat(DateInput.parse(input, TODAY)).contains(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "abc", "next week", "31/02", "32/12", "12/13", "25 abc", "monday", "25/12/2026/1",
            "what are your fees?", "1225"})
    void rejectsUnreadableInput(String input) {
        assertThat(DateInput.parse(input, TODAY)).isEmpty();
    }

    @org.junit.jupiter.api.Test
    void nullIsEmpty() {
        assertThat(DateInput.parse(null, TODAY)).isEmpty();
    }
}
