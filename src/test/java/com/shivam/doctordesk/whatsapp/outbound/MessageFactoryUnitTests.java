package com.shivam.doctordesk.whatsapp.outbound;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.whatsapp.outbound.MessageFactory.Btn;
import com.shivam.doctordesk.whatsapp.outbound.MessageFactory.Row;

import static com.shivam.doctordesk.support.OutMsgs.body;
import static com.shivam.doctordesk.support.OutMsgs.optionIds;
import static org.assertj.core.api.Assertions.assertThat;

@SuppressWarnings("unchecked")
class MessageFactoryUnitTests {

    private static Map<String, Object> action(OutMsg msg) {
        Map<String, Object> interactive = (Map<String, Object>) msg.content().get("interactive");
        return (Map<String, Object>) interactive.get("action");
    }

    private static List<Map<String, Object>> rows(OutMsg msg) {
        List<Map<String, Object>> sections = (List<Map<String, Object>>) action(msg).get("sections");
        return (List<Map<String, Object>>) sections.get(0).get("rows");
    }

    @Test
    void cutKeepsShortStringsAndEllipsisesLongOnes() {
        assertThat(MessageFactory.cut(null, 5)).isEmpty();
        assertThat(MessageFactory.cut("abcde", 5)).isEqualTo("abcde");
        assertThat(MessageFactory.cut("abcdef", 5)).isEqualTo("abcd…").hasSize(5);
    }

    @Test
    void textMessageIsCutTo4096() {
        OutMsg msg = MessageFactory.text("x".repeat(5000));

        assertThat(msg.messageType()).isEqualTo("TEXT");
        assertThat(msg.content()).containsEntry("type", "text");
        assertThat(body(msg)).hasSize(4096).endsWith("…");
        assertThat(msg.appointmentId()).isNull();
    }

    @Test
    void buttonsAreLimitedToThreeWithShortTitles() {
        UUID appointmentId = UUID.randomUUID();
        List<Btn> buttons = List.of(new Btn("a", "A title that is far too long"), new Btn("b", "B"),
                new Btn("c", "C"), new Btn("d", "D"));

        OutMsg msg = MessageFactory.buttons("y".repeat(2000), buttons, appointmentId);

        assertThat(msg.messageType()).isEqualTo("INTERACTIVE");
        assertThat(msg.appointmentId()).isEqualTo(appointmentId);
        assertThat(optionIds(msg)).containsExactly("a", "b", "c");
        assertThat(body(msg)).hasSize(1024);
        Map<String, Object> first = (Map<String, Object>) ((List<Map<String, Object>>) action(msg).get("buttons")).get(0);
        assertThat((String) ((Map<String, Object>) first.get("reply")).get("title")).hasSize(20);
    }

    @Test
    void buttonsWithoutAppointmentHaveNoAppointmentId() {
        assertThat(MessageFactory.buttons("b", List.of(new Btn("a", "A"))).appointmentId()).isNull();
    }

    @Test
    void listIsLimitedToTenRowsWithCutFields() {
        List<Row> input = IntStream.range(0, 12)
                .mapToObj(i -> new Row("r" + i, "Row title that is longer than 24", "d".repeat(100)))
                .toList();

        OutMsg msg = MessageFactory.list("body", "A button text over twenty", "A section title over twenty-four", input);

        assertThat(optionIds(msg)).hasSize(10).startsWith("r0").endsWith("r9");
        Map<String, Object> row = rows(msg).get(0);
        assertThat((String) row.get("title")).hasSize(24);
        assertThat((String) row.get("description")).hasSize(72);
        assertThat((String) action(msg).get("button")).hasSize(20);
        List<Map<String, Object>> sections = (List<Map<String, Object>>) action(msg).get("sections");
        assertThat((String) sections.get(0).get("title")).hasSize(24);
    }

    @Test
    void blankRowDescriptionIsOmitted() {
        OutMsg msg = MessageFactory.list("body", "Pick", "Section",
                List.of(new Row("a", "A", null), new Row("b", "B", "  "), new Row("c", "C", "desc")));

        assertThat(rows(msg).get(0)).doesNotContainKey("description");
        assertThat(rows(msg).get(1)).doesNotContainKey("description");
        assertThat(rows(msg).get(2)).containsEntry("description", "desc");
    }
}
