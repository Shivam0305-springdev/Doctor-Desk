package com.shivam.doctordesk.common;

import java.time.LocalTime;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.support.TestJson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommonHelpersUnitTests {

    @Test
    void phoneE164AddsPlusAndStripsFormatting() {
        assertThat(Phone.e164("91 98831-46865")).isEqualTo("+919883146865");
        assertThat(Phone.e164("+919883146865")).isEqualTo("+919883146865");
        assertThat(Phone.e164(null)).isEmpty();
        assertThat(Phone.e164("abc")).isEmpty();
    }

    @Test
    void phoneDigitsKeepsOnlyDigits() {
        assertThat(Phone.digits("+91 (988) 314-6865")).isEqualTo("919883146865");
        assertThat(Phone.digits(null)).isEmpty();
    }

    @Test
    void phoneMaskShowsOnlyLastFourDigits() {
        assertThat(Phone.mask("+919883146865")).isEqualTo("****6865");
        assertThat(Phone.mask("1234")).isEqualTo("****");
        assertThat(Phone.mask(null)).isEqualTo("****");
    }

    @Test
    void fmtWindowUsesTwelveHourClock() {
        assertThat(Fmt.window(LocalTime.of(10, 0), LocalTime.of(13, 30))).isEqualTo("10:00 AM - 1:30 PM");
    }

    @Test
    void jsonSupportRoundTripsValues() {
        JsonSupport json = TestJson.support();
        String text = json.toJson(Map.of("k", "v"));
        assertThat(text).isEqualTo("{\"k\":\"v\"}");
        assertThat(json.fromJson(text, Map.class)).containsEntry("k", "v");
    }

    @Test
    void jsonSupportWrapsParseFailures() {
        JsonSupport json = TestJson.support();
        assertThatThrownBy(() -> json.fromJson("{not json", Map.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JSON parse failed");
        assertThatThrownBy(() -> json.readTree("{not json"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JSON parse failed");
    }

    @Test
    void jsonSupportReadsTreeForFieldExtraction() {
        JsonSupport json = TestJson.support();
        assertThat(json.readTree("{\"text\":{\"body\":\"hi\"}}")
                .get("text").get("body").asText()).isEqualTo("hi");
    }

    @Test
    void jsonSupportWrapsSerializeFailures() {
        JsonSupport json = TestJson.support();
        Object unserializable = new Object() {
            @SuppressWarnings("unused")
            public String getBoom() {
                throw new IllegalStateException("boom");
            }
        };
        assertThatThrownBy(() -> json.toJson(unserializable))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JSON serialize failed");
    }
}
