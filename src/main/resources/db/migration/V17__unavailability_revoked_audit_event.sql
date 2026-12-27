-- Issue #36: clinic-portal doctor unavailability. Staff can revoke a
-- future unavailability (DELETE /api/doctors/{id}/unavailability/{uid});
-- the record moves to the existing CLOSED status, still-future blocked
-- windows are restored, and the revocation is audited like every other
-- unavailability action (issue #24) — actor and restored-window count
-- only, never the internal reason.
--
-- Rollback (manual, Flyway community has no undo):
--   ALTER TABLE t_unavailability_audit_event
--       DROP CONSTRAINT chk_unavailability_audit_event_type;
--   ALTER TABLE t_unavailability_audit_event
--       ADD CONSTRAINT chk_unavailability_audit_event_type CHECK (event_type IN (
--           'CREATED', 'PREVIEWED', 'CONFIRMED', 'NOTIFICATIONS_ENQUEUED',
--           'PATIENT_RESCHEDULED', 'PATIENT_CANCELLED'));

ALTER TABLE t_unavailability_audit_event
    DROP CONSTRAINT chk_unavailability_audit_event_type;

ALTER TABLE t_unavailability_audit_event
    ADD CONSTRAINT chk_unavailability_audit_event_type CHECK (event_type IN (
        'CREATED', 'PREVIEWED', 'CONFIRMED', 'NOTIFICATIONS_ENQUEUED',
        'PATIENT_RESCHEDULED', 'PATIENT_CANCELLED', 'REVOKED'));
