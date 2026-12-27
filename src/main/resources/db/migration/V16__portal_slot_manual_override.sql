-- Issue #35: clinic-portal doctor schedule / slot-window management.
--
--   * t_slot_windows.manual_override — set when staff change one
--     generated window's capacity or close/reopen it from the portal
--     (PATCH /api/slots/{id}). Template generation/reconciliation
--     (#32) then leaves that window exactly as staff set it instead of
--     silently reverting the capacity or resurrecting a closed window
--     on the next sweep. Staff hand the window back to the template
--     with PATCH {resetToTemplate: true}, which clears the flag and
--     reconciles immediately. Booked windows were already never
--     touched by generation; this extends the same respect to an
--     explicit staff decision on an unbooked window.
--   * consult_mins / slot_duration_mins become real inputs (the portal
--     derives window capacity = floor(windowMinutes / consultMins)
--     unless staff override capacity), so both get a positivity check
--     instead of remaining schema-only defaults.
--
-- Rollback (manual, as with V5-V15):
--   ALTER TABLE t_clinic_master DROP CONSTRAINT chk_clinic_slot_duration_mins;
--   ALTER TABLE t_doctor_master DROP CONSTRAINT chk_doctor_consult_mins;
--   ALTER TABLE t_slot_windows DROP COLUMN manual_override;

ALTER TABLE t_slot_windows
    ADD COLUMN manual_override BOOLEAN NOT NULL DEFAULT FALSE;

-- Repair any non-positive legacy values (schema-only until now) so the
-- checks below cannot fail on existing pilot data.
UPDATE t_doctor_master SET consult_mins = 15 WHERE consult_mins <= 0;
UPDATE t_clinic_master SET slot_duration_mins = 15 WHERE slot_duration_mins <= 0;

ALTER TABLE t_doctor_master
    ADD CONSTRAINT chk_doctor_consult_mins CHECK (consult_mins > 0);

ALTER TABLE t_clinic_master
    ADD CONSTRAINT chk_clinic_slot_duration_mins CHECK (slot_duration_mins > 0);
