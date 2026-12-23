package com.shivam.doctordesk.infrastructure.persistence;

import java.time.OffsetDateTime;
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

    /** Updates only last_inbound_at (used for the 24-hour window). updated_at is unchanged so handoff timeout is not shifted. */
    public void touchInbound(UUID sessionId) {
        jdbc.sql("UPDATE t_chat_sessions SET last_inbound_at = NOW() WHERE id = :id")
                .param("id", sessionId)
                .update();
    }
}
