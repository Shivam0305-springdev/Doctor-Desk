-- Issue #59: the CREATE TABLE statement(s) from this script moved verbatim
-- into the V1__init_schema.sql baseline; only the ALTERs remain here.
-- Issue #24: auditable record of doctor-unavailability actions (parent #13).
-- Who created/confirmed an unavailability, when, how many patients were
-- notified and how they responded. Audit rows carry ids, actor and counts
-- only: never the internal reason, patient names or phone numbers.
--
-- Rollback (manual, Flyway community has no undo):
--   ALTER TABLE t_doctor_unavailability DROP COLUMN confirmed_at;
--   ALTER TABLE t_doctor_unavailability DROP COLUMN confirmed_by;

ALTER TABLE t_doctor_unavailability
    ADD COLUMN confirmed_by VARCHAR(100),
    ADD COLUMN confirmed_at TIMESTAMPTZ;

