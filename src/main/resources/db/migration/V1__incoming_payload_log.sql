-- Stores raw webhook callbacks received from Meta for audit and replay.
CREATE SEQUENCE incoming_payload_log_seq START WITH 1 INCREMENT BY 1;

CREATE TABLE t_incoming_payload_log (
    id BIGINT NOT NULL PRIMARY KEY,
    incoming_payload BYTEA,
    is_payload_verified BOOLEAN,
    reason VARCHAR(255),
    payload_received_at TIMESTAMP,
    payload_verified_at TIMESTAMP
);
