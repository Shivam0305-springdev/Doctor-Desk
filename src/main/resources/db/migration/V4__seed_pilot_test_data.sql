-- Seed pilot clinic, doctor, and windows (idempotent)
WITH clinic_ins AS (
INSERT
INTO t_clinic_master (name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins)
VALUES ('Yerawada Family Clinic', 'REPLACE_WITH_PHONE_NUMBER_ID', '+919800000000', 'Asia/Kolkata', 15)
ON CONFLICT (wa_phone_number_id) DO
UPDATE SET name = EXCLUDED.name
    RETURNING id
    ),
    doc_ins AS (
INSERT
INTO t_doctor_master (clinic_id, name, specialization, consult_mins)
SELECT id, 'Dr. Ananya Kulkarni', 'General Physician', 15
FROM clinic_ins
WHERE NOT EXISTS (
    SELECT 1 FROM t_doctor_master d
    WHERE d.clinic_id = clinic_ins.id
  AND d.name = 'Dr. Ananya Kulkarni'
    )
    RETURNING id
    , clinic_id
    )
INSERT
INTO t_slot_windows (clinic_id, doctor_id, slot_date, window_code, start_time, end_time, capacity, booked_count)
SELECT d.clinic_id,
       d.id,
       CURRENT_DATE,
       v.window_code,
       v.start_time,
       v.end_time,
       4,
       0
FROM doc_ins d
         CROSS JOIN (VALUES ('MORNING_10_11', TIME '10:00', TIME '11:00'),
                            ('MORNING_11_12', TIME '11:00', TIME '12:00'),
                            ('EVENING_17_18', TIME '17:00', TIME '18:00')) AS v(window_code, start_time, end_time)
    ON CONFLICT (clinic_id, doctor_id, slot_date, window_code) DO NOTHING;