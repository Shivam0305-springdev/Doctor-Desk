-- Issue #59: the CREATE TABLE statement(s) from this script moved verbatim
-- into the V1__init_schema.sql baseline; only the ALTERs remain here.
-- Issue #32: recurring doctor schedule templates, clinic holidays, and the
-- provenance link from a generated slot window back to its template.
--
-- A template is one window of one doctor's recurring week (split shifts are
-- several templates for the same day; a weekly off day simply has none).
-- effective_from/effective_to bound the dates the template generates for, so
-- a capacity/timing change can be effective-dated instead of rewriting the
-- past. Overlap between active templates of one doctor/day is rejected by
-- DoctorScheduleService (the effective ranges make a plain unique constraint
-- wrong); the checks below keep every single row sane on its own.
--
-- t_clinic_holiday is a whole-clinic closure for one clinic-local date: the
-- generator creates no windows that day and cancels already-generated
-- unbooked ones. Booked windows are never touched by generation or by
-- template/holiday edits; staff use the unavailability flow (#13) to move
-- those patients.
--
-- t_slot_windows.schedule_template_id records which template generated a
-- window (NULL for seed/manual windows). Reconciliation only ever updates or
-- cancels windows carrying this link, plus unbooked seed/manual windows it
-- adopts when they exactly match a template window code; booked windows are
-- never modified.
--
-- Rollback (manual, as with V5/V6):
--   DROP INDEX idx_slot_schedule_template;
--   ALTER TABLE t_slot_windows DROP COLUMN schedule_template_id;

ALTER TABLE t_slot_windows
    ADD COLUMN schedule_template_id UUID REFERENCES t_doctor_schedule (id);

CREATE INDEX idx_slot_schedule_template
    ON t_slot_windows (clinic_id, doctor_id, slot_date)
    WHERE schedule_template_id IS NOT NULL;
