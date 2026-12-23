package com.shivam.doctordesk.conversation;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.infrastructure.persistence.ClinicRepository.Doctor;
import com.shivam.doctordesk.support.TestJson;
import com.shivam.doctordesk.whatsapp.outbound.OutMsg;

import static com.shivam.doctordesk.support.OutMsgs.body;
import static com.shivam.doctordesk.support.OutMsgs.optionIds;
import static org.assertj.core.api.Assertions.assertThat;

class ConversationModelUnitTests {

    @Test
    void stateFromUnknownOrNullValueIsIdle() {
        assertThat(State.from(null)).isEqualTo(State.IDLE);
        assertThat(State.from("CANCELLED")).isEqualTo(State.IDLE);
        assertThat(State.from("AWAITING_WINDOW")).isEqualTo(State.AWAITING_WINDOW);
    }

    @Test
    void onlyAwaitingStatesAreInBookingFlow() {
        assertThat(State.values())
                .filteredOn(State::inBookingFlow)
                .containsExactlyInAnyOrder(State.AWAITING_DOCTOR, State.AWAITING_DATE,
                        State.AWAITING_WINDOW, State.AWAITING_CONFIRM);
    }

    @Test
    void sessionContextWithersReplaceOneFieldEach() {
        UUID doctor = UUID.randomUUID();
        SessionContext ctx = SessionContext.empty().withDoctor(doctor).withDate("2026-12-24").withWindow("w1");

        assertThat(ctx).isEqualTo(new SessionContext(doctor.toString(), "2026-12-24", "w1"));
        assertThat(ctx.withDoctor(null).doctorId()).isNull();
        assertThat(ctx.withWindow(null)).isEqualTo(new SessionContext(doctor.toString(), "2026-12-24", null));
    }

    @Test
    void sessionContextIgnoresUnknownJsonFields() {
        SessionContext ctx = TestJson.support()
                .fromJson("{\"doctorId\":\"d\",\"date\":\"2026-12-24\",\"legacy\":true}", SessionContext.class);

        assertThat(ctx).isEqualTo(new SessionContext("d", "2026-12-24", null));
    }

    @Test
    void doctorListShowsFirstTenAndDefaultsSpecialization() {
        List<Doctor> doctors = IntStream.range(0, 12)
                .mapToObj(i -> new Doctor(UUID.randomUUID(), "Dr " + i, null))
                .toList();

        OutMsg msg = Replies.doctorList(doctors);

        assertThat(optionIds(msg)).hasSize(10).allMatch(id -> id.startsWith("doc_"));
        assertThat(body(msg)).contains("first 10");
    }

    @Test
    void doctorListWithFewDoctorsHasNoTruncationNote() {
        OutMsg msg = Replies.doctorList(List.of(new Doctor(UUID.randomUUID(), "Dr A", "ENT")));

        assertThat(body(msg)).doesNotContain("first 10");
    }
}
