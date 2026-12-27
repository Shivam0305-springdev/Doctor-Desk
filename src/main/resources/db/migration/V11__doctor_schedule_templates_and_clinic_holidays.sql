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
--   DROP TABLE t_clinic_holiday;
--   DROP TABLE t_doctor_schedule;

CREATE TABLE t_doctor_schedule
(
    id             UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id      UUID        NOT NULL REFERENCES t_clinic_master (id),
    doctor_id      UUID        NOT NULL REFERENCES t_doctor_master (id),
    day_of_week    VARCHAR(9)  NOT NULL, -- MONDAY .. SUNDAY (java.time.DayOfWeek)
    window_code    VARCHAR(30) NOT NULL, -- e.g. 'MORNING_10_11', copied to t_slot_windows
    start_time     TIME        NOT NULL, -- clinic-local time
    end_time       TIME        NOT NULL,
    capacity       INT         NOT NULL DEFAULT 4,
    effective_from DATE        NOT NULL,
    effective_to   DATE,                 -- NULL = open-ended
    is_active      BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_doctor_schedule_day CHECK (day_of_week IN
        ('MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY')),
    CONSTRAINT chk_doctor_schedule_window_code CHECK (char_length(trim(window_code)) BETWEEN 1 AND 30),
    CONSTRAINT chk_doctor_schedule_time_range CHECK (start_time < end_time),
    CONSTRAINT chk_doctor_schedule_capacity CHECK (capacity > 0),
    CONSTRAINT chk_doctor_schedule_effective_range CHECK
        (effective_to IS NULL OR effective_to >= effective_from)
);

CREATE INDEX idx_doctor_schedule_lookup
    ON t_doctor_schedule (clinic_id, doctor_id, day_of_week)
    WHERE is_active = TRUE;
CREATE INDEX idx_doctor_schedule_clinic
    ON t_doctor_schedule (clinic_id, doctor_id);

CREATE TABLE t_clinic_holiday
(
    id           UUID PRIMARY KEY     DEFAULT gen_random_uuid(),
    clinic_id    UUID         NOT NULL REFERENCES t_clinic_master (id),
    holiday_date DATE         NOT NULL, -- clinic-local date
    name         VARCHAR(150) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_clinic_holiday UNIQUE (clinic_id, holiday_date),
    CONSTRAINT chk_clinic_holiday_name CHECK (char_length(trim(name)) BETWEEN 1 AND 150)
);

CREATE INDEX idx_clinic_holiday_lookup
    ON t_clinic_holiday (clinic_id, holiday_date);

ALTER TABLE t_slot_windows
    ADD COLUMN schedule_template_id UUID REFERENCES t_doctor_schedule (id);

CREATE INDEX idx_slot_schedule_template
    ON t_slot_windows (clinic_id, doctor_id, slot_date)
    WHERE schedule_template_id IS NOT NULL;
