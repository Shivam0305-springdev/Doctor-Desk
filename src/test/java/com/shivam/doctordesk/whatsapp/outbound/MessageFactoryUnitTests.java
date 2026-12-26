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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    private static Map<String, Object> template(OutMsg msg) {
        return (Map<String, Object>) msg.content().get("template");
    }

    private static List<Map<String, Object>> components(OutMsg msg) {
        return (List<Map<String, Object>>) template(msg).get("components");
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

    @Test
    void templateCarriesNameLanguageBodyParamsAndButtonPayloadsInOrder() {
        UUID appointmentId = UUID.randomUUID();

        OutMsg msg = MessageFactory.template("doctor_unavailable_reschedule_v1", "en",
                List.of("Test Clinic", "Dr Rao", "28 Dec 2026", "10:00 AM - 11:00 AM"),
                List.of("resched_" + appointmentId, "cancelyes_" + appointmentId),
                appointmentId);

        assertThat(msg.messageType()).isEqualTo("TEMPLATE");
        assertThat(msg.appointmentId()).isEqualTo(appointmentId);
        assertThat(msg.content()).containsEntry("type", "template");
        assertThat(template(msg))
                .containsEntry("name", "doctor_unavailable_reschedule_v1")
                .containsEntry("language", Map.of("code", "en"));

        List<Map<String, Object>> components = components(msg);
        assertThat(components).hasSize(3);

        Map<String, Object> body = components.get(0);
        assertThat(body).containsEntry("type", "body");
        List<Map<String, Object>> parameters = (List<Map<String, Object>>) body.get("parameters");
        assertThat(parameters).containsExactly(
                Map.of("type", "text", "text", "Test Clinic"),
                Map.of("type", "text", "text", "Dr Rao"),
                Map.of("type", "text", "text", "28 Dec 2026"),
                Map.of("type", "text", "text", "10:00 AM - 11:00 AM"));

        Map<String, Object> reschedule = components.get(1);
        assertThat(reschedule)
                .containsEntry("type", "button")
                .containsEntry("sub_type", "quick_reply")
                .containsEntry("index", "0")
                .containsEntry("parameters",
                        List.of(Map.of("type", "payload", "payload", "resched_" + appointmentId)));

        Map<String, Object> cancel = components.get(2);
        assertThat(cancel)
                .containsEntry("type", "button")
                .containsEntry("sub_type", "quick_reply")
                .containsEntry("index", "1")
                .containsEntry("parameters",
                        List.of(Map.of("type", "payload", "payload", "cancelyes_" + appointmentId)));
    }

    @Test
    void templateWithoutParamsOrButtonsOmitsComponents() {
        OutMsg msg = MessageFactory.template("hello_world", "en_US", null, null);

        assertThat(msg.messageType()).isEqualTo("TEMPLATE");
        assertThat(msg.appointmentId()).isNull();
        assertThat(template(msg))
                .containsEntry("name", "hello_world")
                .containsEntry("language", Map.of("code", "en_US"))
                .doesNotContainKey("components");

        OutMsg emptyLists = MessageFactory.template("hello_world", "en_US", List.of(), List.of());
        assertThat(template(emptyLists)).doesNotContainKey("components");
    }

    @Test
    void templateWithOnlyButtonsOmitsBodyComponent() {
        OutMsg msg = MessageFactory.template("some_template", "en", List.of(), List.of("payload_1"));

        assertThat(components(msg)).hasSize(1);
        assertThat(components(msg).get(0))
                .containsEntry("type", "button")
                .containsEntry("index", "0");
    }

    @Test
    void templateRejectsBlankNameLanguageParamsAndPayloads() {
        assertThatThrownBy(() -> MessageFactory.template(" ", "en", List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template name");
        assertThatThrownBy(() -> MessageFactory.template(null, "en", List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MessageFactory.template("name", "", List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template language");
        assertThatThrownBy(() -> MessageFactory.template("name", null, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MessageFactory.template("name", "en", List.of("ok", " "), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("body parameter");
        assertThatThrownBy(() -> MessageFactory.template("name", "en", List.of(), List.of("")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("button payload");
    }
}
