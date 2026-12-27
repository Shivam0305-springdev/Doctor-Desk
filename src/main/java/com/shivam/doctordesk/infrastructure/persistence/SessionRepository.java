package com.shivam.doctordesk.infrastructure.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class SessionRepository {

    public record ChatSession(UUID id, String state, String contextJson, OffsetDateTime updatedAt) {
    }

    private final JdbcClient jdbc;

    public SessionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Create the session if needed and lock the row with FOR UPDATE.
     * This ensures two messages for the same patient are not processed concurrently.
     * This method should be called inside a transaction.
     */
    public ChatSession lockOrCreate(UUID clinicId, String phone) {
        jdbc.sql("""
                        INSERT INTO t_chat_sessions (clinic_id, patient_phone)
                        VALUES (:c, :p)
                        ON CONFLICT (clinic_id, patient_phone) DO NOTHING
                        """)
                .param("c", clinicId)
                .param("p", phone)
                .update();

        return jdbc.sql("""
                        SELECT id, state, CAST(context_json AS text) AS ctx, updated_at
                        FROM t_chat_sessions
                        WHERE clinic_id = :c AND patient_phone = :p
                        FOR UPDATE
                        """)
                .param("c", clinicId)
                .param("p", phone)
                .query((rs, i) -> new ChatSession(
                        rs.getObject("id", UUID.class),
                        rs.getString("state"),
                        rs.getString("ctx"),
                        rs.getObject("updated_at", OffsetDateTime.class)))
                .single();
    }

    public void save(UUID sessionId, String state, String contextJson) {
        jdbc.sql("""
                        UPDATE t_chat_sessions
                        SET state = :s, context_json = CAST(:ctx AS jsonb),
                            last_inbound_at = NOW(), version = version + 1, updated_at = NOW()
                        WHERE id = :id
                        """)
                .param("s", state)
                .param("ctx", contextJson)
                .param("id", sessionId)
                .update();
    }

    /**
     * A session row locked for a staff action (issue #26), with the version
     * the conditional transition checks. Staff actions take the same row
     * lock the conversation flow takes in {@link #lockOrCreate}, so a staff
     * return-to-bot racing a patient message serialises instead of losing
     * the message or double-replying: whichever transaction locks first
     * wins, and the other then sees the resulting state.
     */
    public record LockedSession(UUID id, UUID clinicId, String patientPhone, String state,
                                String contextJson, long version, Instant updatedAt,
                                Instant lastInboundAt) {
    }

    /**
     * Locks one session of one clinic by id ({@code FOR UPDATE}); empty for
     * an unknown id or a session of another clinic. Must be called inside
     * a transaction — the lock is held until it commits.
     */
    public Optional<LockedSession> lockById(UUID clinicId, UUID sessionId) {
        return jdbc.sql("""
                        SELECT id, clinic_id, patient_phone, state,
                               CAST(context_json AS text) AS ctx, version, updated_at, last_inbound_at
                        FROM t_chat_sessions
                        WHERE clinic_id = :c AND id = :id
                        FOR UPDATE
                        """)
                .param("c", clinicId)
                .param("id", sessionId)
                .query((rs, i) -> new LockedSession(
                        rs.getObject("id", UUID.class),
                        rs.getObject("clinic_id", UUID.class),
                        rs.getString("patient_phone"),
                        rs.getString("state"),
                        rs.getString("ctx"),
                        rs.getLong("version"),
                        rs.getObject("updated_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("last_inbound_at", OffsetDateTime.class) == null
                                ? null : rs.getObject("last_inbound_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    /**
     * Conditional state transition for staff actions (return-to-bot):
     * applies only while the session is still in {@code expectedState} at
     * {@code expectedVersion}, bumping the version. Returns false when a
     * concurrent patient message or staff action changed the session
     * first, so exactly one return-to-bot transition (and one patient
     * notice) ever happens. Unlike {@link #save} this does not touch
     * {@code last_inbound_at} — a staff action is not patient activity and
     * must not extend the 24-hour window.
     */
    public boolean transition(UUID sessionId, long expectedVersion, String expectedState,
                              String newState, String contextJson) {
        return jdbc.sql("""
                        UPDATE t_chat_sessions
                        SET state = :newState, context_json = CAST(:ctx AS jsonb),
                            version = version + 1, updated_at = NOW()
                        WHERE id = :id AND version = :version AND state = :expectedState
                        """)
                .param("newState", newState)
                .param("ctx", contextJson)
                .param("id", sessionId)
                .param("version", expectedVersion)
                .param("expectedState", expectedState)
                .update() > 0;
    }

    /** Current state of one session of one clinic, without locking; empty if unknown. */
    public Optional<String> findState(UUID clinicId, UUID sessionId) {
        return jdbc.sql("SELECT state FROM t_chat_sessions WHERE clinic_id = :c AND id = :id")
                .param("c", clinicId).param("id", sessionId)
                .query(String.class).optional();
    }

    /** Updates only last_inbound_at (used for the 24-hour window). updated_at is unchanged so handoff timeout is not shifted. */
    public void touchInbound(UUID sessionId) {
        jdbc.sql("UPDATE t_chat_sessions SET last_inbound_at = NOW() WHERE id = :id")
                .param("id", sessionId)
                .update();
    }
}
