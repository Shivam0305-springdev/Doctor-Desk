-- Issue #59: rich DEV-ONLY seed data (repeatable migration).
--
-- Loaded only when the `dev` Spring profile adds db/migration-dev to
-- spring.flyway.locations (application-dev.yaml). The default/prod
-- profile never sees this file, so no seed data reaches production.
-- The old V4 pilot seed that ran in every environment is deleted.
--
-- What a fresh dev database gets, relative to CURRENT_DATE so the
-- portal and the AI agent always see a realistic "today":
--   * 2 clinics with full profiles (address, fee, services, FAQ),
--     6 doctors across specialities, schedule templates, holidays
--   * slot windows from 14 days ago to 30 days ahead (weekday /
--     weekend pattern, morning + evening, full / partial / empty,
--     unavailable and manually blocked examples)
--   * 88 patients (repeat vs new, family bookings on one phone,
--     duplicate phone-format variants, name-source variants,
--     opted-out patients, Hindi / Hinglish / English preferences)
--   * 165 appointments across CONFIRMED / BOOKED_EXPECTED /
--     CANCELLED / COMPLETED / NO_SHOW / RESCHEDULE_REQUIRED /
--     OVERFLOW_REVIEW, WhatsApp / walk-in / portal sources
--   * doctor unavailability in every state + audit trail, patient
--     notification outbox (initial + reminder, sent / failed /
--     queued / skipped), handoff episodes + staff actions, chat
--     sessions and inbound/outbound message history
--   * portal logins (see docs/DEV_SEED.md; password DoctorDesk@123)
--
-- Deterministic: fixed UUIDs in the 00000000-0000-4000-8000-*
-- namespace and fixed arithmetic patterns instead of random(), so
-- every fresh dev database looks the same shape. All names, phones
-- (+9198/+9197 test ranges) and messages are invented; no real PII.
-- Idempotent: every insert is ON CONFLICT DO NOTHING, so re-running
-- this repeatable migration (Flyway re-runs it when its checksum
-- changes) never duplicates rows. Dates are anchored at first run;
-- reset the dev database to re-anchor them (docs/DEV_SEED.md).

-- ---------------------------------------------------------------------
-- Clinics (full portal/AI profile, issue #38 fields included)
-- ---------------------------------------------------------------------
INSERT INTO t_clinic_master
    (id, name, wa_phone_number_id, wa_display_phone, timezone, slot_duration_mins,
     is_active, handoff_escalation_minutes, address, city, contact_phone,
     contact_email, consultation_fee_paise, services_json, faq_json,
     profile_version, profile_updated_at)
VALUES
    ('00000000-0000-4000-8000-000000001001', 'Yerawada Family Clinic',
     'DEV_PHONE_NUMBER_ID_1', '+919800000001', 'Asia/Kolkata', 15, TRUE, 15,
     '12, Airport Road, Yerawada', 'Pune', '+919800000001',
     'reception@yerawada.example', 50000,
     '["General consultation","Child care","Dental checkup","Orthopaedic review","Fever and follow-up care"]',
     '[{"question":"What are the clinic timings?","answer":"Monday to Saturday, 10 AM to 12 PM and 5 PM to 7 PM. Sunday closed."},'
     || '{"question":"What is the consultation fee?","answer":"Rs 500 for a general consultation."},'
     || '{"question":"How do I reschedule?","answer":"Reply on WhatsApp with your new preferred day and we will move your booking."}]',
     3, NOW()),
    ('00000000-0000-4000-8000-000000001002', 'Kothrud Skin and Family Clinic',
     'DEV_PHONE_NUMBER_ID_2', '+919700000002', 'Asia/Kolkata', 15, TRUE, 20,
     '4, Paud Road, Kothrud', 'Pune', '+919700000002',
     'hello@kothrud.example', 70000,
     '["General consultation","Skin and hair","Allergy review"]',
     '[{"question":"Do you see walk-ins?","answer":"Yes, walk-ins are seen after booked patients in the same window."}]',
     2, NOW())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Doctors
-- ---------------------------------------------------------------------
INSERT INTO t_doctor_master (id, clinic_id, name, specialization, consult_mins, is_active)
VALUES
    ('00000000-0000-4000-8000-000000002001', '00000000-0000-4000-8000-000000001001', 'Dr. Ananya Kulkarni', 'General Physician', 15, TRUE),
    ('00000000-0000-4000-8000-000000002002', '00000000-0000-4000-8000-000000001001', 'Dr. Rohit Sharma', 'Paediatrician', 15, TRUE),
    ('00000000-0000-4000-8000-000000002003', '00000000-0000-4000-8000-000000001001', 'Dr. Sneha Patil', 'Dentist', 20, TRUE),
    ('00000000-0000-4000-8000-000000002004', '00000000-0000-4000-8000-000000001001', 'Dr. Vikram Desai', 'Orthopaedic', 15, TRUE),
    ('00000000-0000-4000-8000-000000002005', '00000000-0000-4000-8000-000000001002', 'Dr. Meera Joshi', 'General Physician', 15, TRUE),
    ('00000000-0000-4000-8000-000000002006', '00000000-0000-4000-8000-000000001002', 'Dr. Arjun Nair', 'Dermatologist', 20, TRUE)
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Portal logins. Password for every dev user: DoctorDesk@123
-- (BCrypt hash below; dev only, never reuse outside a laptop).
-- ---------------------------------------------------------------------
INSERT INTO t_clinic_user
    (id, clinic_id, name, email, phone, password_hash, role, doctor_id, active, last_login_at)
VALUES
    ('00000000-0000-4000-8000-000000007001', '00000000-0000-4000-8000-000000001001',
     'Dev Admin', 'admin@yerawada.example', '+919800000101',
     '$2a$10$3T2Y0ENCK19hydFRgCQXOOeaGi2swZ0/RUkmOYT2Jtn3cD13Tp7Ry', 'ADMIN', NULL, TRUE, NOW()),
    ('00000000-0000-4000-8000-000000007002', '00000000-0000-4000-8000-000000001001',
     'Dev Reception', 'reception@yerawada.example', '+919800000102',
     '$2a$10$3T2Y0ENCK19hydFRgCQXOOeaGi2swZ0/RUkmOYT2Jtn3cD13Tp7Ry', 'RECEPTION', NULL, TRUE, NOW()),
    ('00000000-0000-4000-8000-000000007003', '00000000-0000-4000-8000-000000001001',
     'Dr. Ananya Kulkarni', 'ananya@yerawada.example', '+919800000103',
     '$2a$10$3T2Y0ENCK19hydFRgCQXOOeaGi2swZ0/RUkmOYT2Jtn3cD13Tp7Ry', 'DOCTOR',
     '00000000-0000-4000-8000-000000002001', TRUE, NOW()),
    ('00000000-0000-4000-8000-000000007004', '00000000-0000-4000-8000-000000001002',
     'Dev Admin Kothrud', 'admin@kothrud.example', '+919700000104',
     '$2a$10$3T2Y0ENCK19hydFRgCQXOOeaGi2swZ0/RUkmOYT2Jtn3cD13Tp7Ry', 'ADMIN', NULL, TRUE, NULL)
ON CONFLICT DO NOTHING;

-- Staff WhatsApp numbers for handoff alerts (issue #25).
INSERT INTO t_clinic_notification_contacts (id, clinic_id, label, phone_e164, is_active)
VALUES
    ('00000000-0000-4000-8000-000000007101', '00000000-0000-4000-8000-000000001001', 'Reception desk', '+919800000201', TRUE),
    ('00000000-0000-4000-8000-000000007102', '00000000-0000-4000-8000-000000001001', 'Clinic manager', '+919800000202', TRUE),
    ('00000000-0000-4000-8000-000000007103', '00000000-0000-4000-8000-000000001002', 'Reception desk', '+919700000203', TRUE)
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Schedule templates (issue #32): Mon-Sat morning + evening for most
-- doctors; the dentist works Mon/Wed/Fri/Sat, the dermatologist
-- Tue/Thu/Sat. Sunday is the weekly off day for everyone.
-- ---------------------------------------------------------------------
INSERT INTO t_doctor_schedule
    (id, clinic_id, doctor_id, day_of_week, window_code, start_time, end_time,
     capacity, effective_from, effective_to, is_active)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(8000 + row_number() OVER (ORDER BY d.id, w.window_code, day)), 12, '0'))::uuid,
       d.clinic_id, d.id, day, w.window_code, w.start_time, w.end_time,
       CASE WHEN d.consult_mins >= 20 THEN 6 ELSE 8 END,
       CURRENT_DATE - 60, NULL, TRUE
FROM t_doctor_master d
CROSS JOIN unnest(ARRAY['MONDAY','TUESDAY','WEDNESDAY','THURSDAY','FRIDAY','SATURDAY']) AS day
CROSS JOIN (VALUES ('MORNING_10_12', TIME '10:00', TIME '12:00'),
                   ('EVENING_17_19', TIME '17:00', TIME '19:00'))
           AS w(window_code, start_time, end_time)
WHERE d.id IN ('00000000-0000-4000-8000-000000002001','00000000-0000-4000-8000-000000002002',
               '00000000-0000-4000-8000-000000002003','00000000-0000-4000-8000-000000002004',
               '00000000-0000-4000-8000-000000002005','00000000-0000-4000-8000-000000002006')
  AND (d.id <> '00000000-0000-4000-8000-000000002003' OR day IN ('MONDAY','WEDNESDAY','FRIDAY','SATURDAY'))
  AND (d.id <> '00000000-0000-4000-8000-000000002006' OR day IN ('TUESDAY','THURSDAY','SATURDAY'))
ON CONFLICT DO NOTHING;

-- Clinic holidays (no windows are generated on these dates).
INSERT INTO t_clinic_holiday (id, clinic_id, holiday_date, name)
VALUES
    ('00000000-0000-4000-8000-000000008501', '00000000-0000-4000-8000-000000001001', CURRENT_DATE - 5, 'Clinic deep-clean day'),
    ('00000000-0000-4000-8000-000000008502', '00000000-0000-4000-8000-000000001001', CURRENT_DATE + 9, 'Clinic maintenance day'),
    ('00000000-0000-4000-8000-000000008503', '00000000-0000-4000-8000-000000001001', CURRENT_DATE + 23, 'Festival holiday'),
    ('00000000-0000-4000-8000-000000008504', '00000000-0000-4000-8000-000000001002', CURRENT_DATE + 12, 'Staff training day')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Doctor unavailability in every state (issues #13/#36).
-- ---------------------------------------------------------------------
INSERT INTO t_doctor_unavailability
    (id, clinic_id, doctor_id, unavailable_date, from_time, to_time, kind,
     reason_internal, status, created_by, confirmed_by, confirmed_at)
VALUES
    ('00000000-0000-4000-8000-000000009001', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000002001', CURRENT_DATE + 3, NULL, NULL, 'LEAVE',
     'Family function (dev seed)', 'CONFIRMED', 'Dev Admin', 'Dev Admin', NOW() - INTERVAL '2 hours'),
    ('00000000-0000-4000-8000-000000009002', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000002002', CURRENT_DATE + 5, TIME '17:00', TIME '20:00', 'BREAK',
     'Conference talk (dev seed)', 'NOTIFIED', 'Dev Reception', 'Dev Reception', NOW() - INTERVAL '1 day'),
    ('00000000-0000-4000-8000-000000009003', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000002003', CURRENT_DATE + 2, NULL, NULL, 'LEAVE',
     'Not yet confirmed (dev seed)', 'DRAFT', 'Dev Reception', NULL, NULL),
    ('00000000-0000-4000-8000-000000009004', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000002004', CURRENT_DATE - 3, NULL, NULL, 'LEAVE',
     'Past leave, already handled (dev seed)', 'CLOSED', 'Dev Admin', 'Dev Admin', NOW() - INTERVAL '4 days'),
    ('00000000-0000-4000-8000-000000009005', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000002001', CURRENT_DATE - 1, TIME '17:00', TIME '19:00', 'BREAK',
     'Revoked after patients moved (dev seed)', 'CLOSED', 'Dev Admin', 'Dev Admin', NOW() - INTERVAL '2 days'),
    ('00000000-0000-4000-8000-000000009006', '00000000-0000-4000-8000-000000001002',
     '00000000-0000-4000-8000-000000002005', CURRENT_DATE + 6, NULL, NULL, 'LEAVE',
     'Personal work (dev seed)', 'CONFIRMED', 'Dev Admin Kothrud', 'Dev Admin Kothrud', NOW() - INTERVAL '3 hours')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Patients: 84 generated + 4 duplicate phone-format variants.
-- Repeat/new, language preference and opt-out are encoded in notes
-- and flags so portal lists and AI context queries look realistic.
-- ---------------------------------------------------------------------
INSERT INTO t_patient_master
    (id, clinic_id, phone_e164, full_name, opted_out, name_source, notes,
     opted_out_at, opt_out_source, created_at, updated_at)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(3000 + i), 12, '0'))::uuid,
       CASE WHEN i <= 68 THEN '00000000-0000-4000-8000-000000001001'::uuid
            ELSE '00000000-0000-4000-8000-000000001002'::uuid END,
       (CASE WHEN i <= 68 THEN '+9198' ELSE '+9197' END)
           || lpad((10000000 + i * 137)::text, 8, '0'),
       CASE WHEN i % 23 = 0 THEN NULL
            ELSE (ARRAY['Aarav','Priya','Rahul','Sneha','Amit','Kavita','Rohan','Neha',
                        'Vikram','Pooja','Arjun','Divya','Kiran','Meera','Sanjay','Anita',
                        'Nikhil','Ritu','Manish','Shreya'])[1 + (i % 20)]
                 || ' '
                 || (ARRAY['Patil','Sharma','Kulkarni','Desai','Joshi','Nair','Gupta','Iyer',
                           'Khan','More','Shinde','Pawar'])[1 + ((i * 7) % 12)]
       END,
       i % 17 = 0,
       CASE WHEN i % 23 = 0 THEN NULL
            WHEN i % 4 = 0 THEN 'PATIENT_CONFIRMED'
            WHEN i % 4 = 1 THEN 'WHATSAPP_PROFILE'
            WHEN i % 4 = 2 THEN 'STAFF_ENTERED'
            ELSE 'PATIENT_CONFIRMED' END,
       'Age ' || (4 + (i * 11) % 78) || ', '
           || (ARRAY['Female','Male'])[1 + (i % 2)] || ', prefers '
           || (ARRAY['Hindi','Hinglish','English','Marathi'])[1 + (i % 4)] || '. '
           || (ARRAY['Repeat patient, follow-up due.','New patient from WhatsApp.',
                     'Family bookings usually on this number.','Prefers morning slots.',
                     'Prefers evening slots after office.','Diabetic, regular review.',
                     'Child patient, parent messages on this number.'])[1 + (i % 7)],
       CASE WHEN i % 17 = 0 THEN NOW() - ((i % 9) + 1) * INTERVAL '1 day' END,
       CASE WHEN i % 17 = 0 THEN (ARRAY['STOP','PORTAL'])[1 + (i % 2)] END,
       NOW() - ((i * 3) % 50) * INTERVAL '1 day',
       NOW() - (i % 10) * INTERVAL '1 day'
FROM generate_series(1, 84) AS i
ON CONFLICT DO NOTHING;

-- Duplicate rows for the merge flow (issue #38): same canonical
-- number as patients 1-4, stored in variant formats.
INSERT INTO t_patient_master
    (id, clinic_id, phone_e164, full_name, opted_out, name_source, notes)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(3084 + i), 12, '0'))::uuid,
       '00000000-0000-4000-8000-000000001001'::uuid,
       (ARRAY['0','91','+91 ',''])[i]
           || substring(p.phone_e164 FROM 4),
       p.full_name, FALSE, 'WHATSAPP_PROFILE',
       'Duplicate phone-format variant for merge demo (dev seed).'
FROM generate_series(1, 4) AS i
JOIN t_patient_master p
  ON p.id = ('00000000-0000-4000-8000-' || lpad(to_hex(3000 + i), 12, '0'))::uuid
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Slot windows: 14 days back to 30 days ahead, following the
-- schedule pattern, skipping Sundays and holidays. Confirmed /
-- notified unavailability marks its windows UNAVAILABLE; one future
-- window is manually BLOCKED and one has a manual capacity override.
-- ---------------------------------------------------------------------
INSERT INTO t_slot_windows
    (id, clinic_id, doctor_id, slot_date, window_code, start_time, end_time,
     capacity, booked_count, is_active, is_available, status, manual_override,
     schedule_template_id)
SELECT ('00000000-0000-4000-8000-'
        || lpad(to_hex(100000 + d.idx * 1000 + (off + 14) * 2 + w.idx), 12, '0'))::uuid,
       d.clinic_id, d.id, CURRENT_DATE + off, w.window_code, w.start_time, w.end_time,
       CASE WHEN d.id = '00000000-0000-4000-8000-000000002001' AND off = 4
                 AND w.window_code = 'MORNING_10_12' THEN 5
            WHEN d.consult_mins >= 20 THEN 6
            ELSE 6 + ((off + d.idx) % 3) END,
       0, TRUE,
       NOT unavailable
           AND NOT (d.id = '00000000-0000-4000-8000-000000002004' AND off = 7
                    AND w.window_code = 'EVENING_17_19'),
       CASE WHEN unavailable THEN 'UNAVAILABLE'
            WHEN d.id = '00000000-0000-4000-8000-000000002004' AND off = 7
                 AND w.window_code = 'EVENING_17_19' THEN 'BLOCKED'
            ELSE 'AVAILABLE' END,
       (d.id = '00000000-0000-4000-8000-000000002001' AND off = 4
            AND w.window_code = 'MORNING_10_12')
       OR (d.id = '00000000-0000-4000-8000-000000002004' AND off = 7
            AND w.window_code = 'EVENING_17_19'),
       (SELECT s.id FROM t_doctor_schedule s
         WHERE s.doctor_id = d.id AND s.window_code = w.window_code
           AND s.day_of_week = (ARRAY['SUNDAY','MONDAY','TUESDAY','WEDNESDAY',
                                     'THURSDAY','FRIDAY','SATURDAY'])
                            [1 + extract(dow FROM CURRENT_DATE + off)::int]
         LIMIT 1)
FROM (SELECT id, clinic_id, consult_mins,
             row_number() OVER (ORDER BY id) AS idx
      FROM t_doctor_master
      WHERE id IN ('00000000-0000-4000-8000-000000002001','00000000-0000-4000-8000-000000002002',
                   '00000000-0000-4000-8000-000000002003','00000000-0000-4000-8000-000000002004',
                   '00000000-0000-4000-8000-000000002005','00000000-0000-4000-8000-000000002006')) d
CROSS JOIN generate_series(-14, 30) AS off
CROSS JOIN (VALUES (0, 'MORNING_10_12', TIME '10:00', TIME '12:00'),
                   (1, 'EVENING_17_19', TIME '17:00', TIME '19:00'))
           AS w(idx, window_code, start_time, end_time)
CROSS JOIN LATERAL (SELECT EXISTS (
    SELECT 1 FROM t_doctor_unavailability u
    WHERE u.doctor_id = d.id
      AND u.unavailable_date = CURRENT_DATE + off
      AND u.status IN ('CONFIRMED','NOTIFIED')
      AND (u.from_time IS NULL
           OR (w.start_time < u.to_time AND u.from_time < w.end_time))
) AS unavailable) x
WHERE extract(dow FROM CURRENT_DATE + off) <> 0
  AND (d.id <> '00000000-0000-4000-8000-000000002003'
       OR extract(dow FROM CURRENT_DATE + off) IN (1, 3, 5, 6))
  AND (d.id <> '00000000-0000-4000-8000-000000002006'
       OR extract(dow FROM CURRENT_DATE + off) IN (2, 4, 6))
  AND NOT EXISTS (SELECT 1 FROM t_clinic_holiday h
                  WHERE h.clinic_id = d.clinic_id
                    AND h.holiday_date = CURRENT_DATE + off)
ON CONFLICT DO NOTHING;

-- A manually blocked window is not available either (chk constraint).
UPDATE t_slot_windows SET is_available = FALSE
WHERE status = 'BLOCKED' AND is_available = TRUE
  AND id::text LIKE '00000000-0000-4000-8000-%';

-- ---------------------------------------------------------------------
-- Appointments: 165 across past / future / reschedule / today.
-- Window and patient picks are fixed arithmetic strides, so the
-- spread is random-looking but reproducible; every 5th booking
-- reuses an early patient so repeat-patient queries have signal.
-- ---------------------------------------------------------------------
WITH windows AS (
    SELECT w.*,
           row_number() OVER (PARTITION BY category ORDER BY slot_date, doctor_id, start_time) AS rn,
           count(*) OVER (PARTITION BY category) AS cnt
    FROM (SELECT sw.*,
                 CASE WHEN sw.status = 'BLOCKED' THEN 'BLOCKED'
                      WHEN sw.status = 'UNAVAILABLE' AND sw.slot_date >= CURRENT_DATE
                           THEN 'RESCHED'
                      WHEN sw.slot_date < CURRENT_DATE THEN 'PAST'
                      WHEN sw.slot_date <= CURRENT_DATE + 1 THEN 'TODAY'
                      ELSE 'FUTURE' END AS category
          FROM t_slot_windows sw
          WHERE sw.id::text LIKE '00000000-0000-4000-8000-%') w
),
patients AS (
    SELECT p.*,
           row_number() OVER (PARTITION BY clinic_id ORDER BY id) AS rn,
           count(*) OVER (PARTITION BY clinic_id) AS cnt
    FROM t_patient_master p
    WHERE p.id::text LIKE '00000000-0000-4000-8000-%'
      AND p.phone_e164 ~ '^\+91[0-9]{10}$'
),
series AS (
    SELECT i,
           CASE WHEN i <= 60 THEN 'PAST'
                WHEN i <= 130 THEN 'FUTURE'
                WHEN i <= 145 THEN 'RESCHED'
                ELSE 'TODAY' END AS category
    FROM generate_series(1, 165) AS i
),
picked AS (
    SELECT s.i, s.category, w.id AS window_id, w.clinic_id, w.doctor_id,
           w.slot_date, w.start_time, p.id AS patient_id
    FROM series s
    JOIN windows w
      ON w.category = s.category
     AND w.rn = 1 + ((s.i * 37) % w.cnt)
    JOIN patients p
      ON p.clinic_id = w.clinic_id
     AND p.rn = 1 + (CASE WHEN s.i % 5 = 0 THEN (s.i / 5) % 8
                          ELSE (s.i * 29) % p.cnt END)
)
INSERT INTO t_appointment_master
    (id, clinic_id, doctor_id, patient_id, slot_window_id, queue_position,
     expected_time_note, status, notes, source, created_at, updated_at)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(200000 + i), 12, '0'))::uuid,
       clinic_id, doctor_id, patient_id, window_id,
       row_number() OVER (PARTITION BY window_id ORDER BY i),
       'Expected ~' || to_char(start_time + ((i % 4) * 15) * INTERVAL '1 minute', 'HH12:MI AM')
           || ' (subject to queue)',
       CASE category
           WHEN 'PAST' THEN (ARRAY['COMPLETED','COMPLETED','COMPLETED','NO_SHOW','CANCELLED'])[1 + (i % 5)]
           WHEN 'FUTURE' THEN (ARRAY['CONFIRMED','CONFIRMED','BOOKED_EXPECTED','CONFIRMED','CANCELLED'])[1 + (i % 5)]
           WHEN 'RESCHED' THEN 'RESCHEDULE_REQUIRED'
           ELSE (ARRAY['CONFIRMED','CONFIRMED','BOOKED_EXPECTED','OVERFLOW_REVIEW'])[1 + (i % 4)]
       END,
       (ARRAY['Fever since yesterday','Follow-up review','Dental pain, left side',
              'Child vaccination enquiry','Back pain after lifting','BP review',
              'Skin rash, itching','Throat infection','Routine checkup',
              'Report review with doctor'])[1 + (i % 10)]
           || CASE WHEN i % 11 = 0 THEN ' (booked for mother on same phone)'
                   WHEN i % 13 = 0 THEN ' (rescheduled from previous week)'
                   WHEN i % 7 = 0 THEN ' (patient asked in Hindi)'
                   ELSE '' END,
       (ARRAY['WHATSAPP','WHATSAPP','WALK_IN','PORTAL'])[1 + (i % 4)],
       least(slot_date, CURRENT_DATE) - (i % 5) * INTERVAL '1 day',
       least(slot_date, CURRENT_DATE)
FROM picked
ON CONFLICT DO NOTHING;

-- booked_count mirrors seats actually taken (cancelled frees its seat).
UPDATE t_slot_windows w
SET booked_count = least(w.capacity, (
        SELECT count(*) FROM t_appointment_master a
        WHERE a.slot_window_id = w.id AND a.status <> 'CANCELLED'))
WHERE w.id::text LIKE '00000000-0000-4000-8000-%';

-- ---------------------------------------------------------------------
-- Chat sessions + message history (Hinglish / ambiguous examples).
-- ---------------------------------------------------------------------
INSERT INTO t_chat_sessions
    (id, clinic_id, patient_phone, state, context_json, last_inbound_at)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(400000 + i), 12, '0'))::uuid,
       p.clinic_id, p.phone_e164,
       (ARRAY['HUMAN_HANDOFF','IDLE','IDLE','AWAITING_WINDOW','BOOKED_EXPECTED','HUMAN_HANDOFF'])[1 + (i % 6)],
       ('{"seed":true,"language":"' || (ARRAY['hi','hinglish','en'])[1 + (i % 3)] || '"}')::jsonb,
       NOW() - (i * 37 % 600) * INTERVAL '1 minute'
FROM generate_series(1, 18) AS i
JOIN t_patient_master p
  ON p.id = ('00000000-0000-4000-8000-' || lpad(to_hex(3000 + i), 12, '0'))::uuid
ON CONFLICT DO NOTHING;

INSERT INTO t_inbound_messages
    (id, clinic_id, wamid, from_phone, msg_type, text_body, received_at)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(410000 + i), 12, '0'))::uuid,
       p.clinic_id, 'wamid.dev-seed-in-' || i, p.phone_e164, 'TEXT',
       (ARRAY['Kal subah appointment milega kya?','Doctor sahab aaj hai kya',
              'Mujhe 5 baje wala slot chahiye','Report dikhana tha, kab aau?',
              'Bacche ko bukhar hai, aaj dikha sakte hai?','Reschedule karna hai, parso chalega',
              'Fees kitni hai?','Evening me dentist milega?'])[1 + (i % 8)],
       NOW() - (i * 53 % 2880) * INTERVAL '1 minute'
FROM generate_series(1, 30) AS i
JOIN t_patient_master p
  ON p.id = ('00000000-0000-4000-8000-' || lpad(to_hex(3000 + (i % 18) + 1), 12, '0'))::uuid
ON CONFLICT DO NOTHING;

INSERT INTO t_outbound_messages
    (id, clinic_id, appointment_id, to_phone, message_type, idempotency_key,
     wamid, status, payload_json, error_code, created_at, updated_at)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(420000 + i), 12, '0'))::uuid,
       p.clinic_id, NULL, p.phone_e164,
       (ARRAY['TEXT','TEMPLATE','INTERACTIVE'])[1 + (i % 3)],
       'dev-seed-out-' || i,
       CASE WHEN i % 6 = 0 THEN NULL ELSE 'wamid.dev-seed-out-' || i END,
       (ARRAY['DELIVERED','READ','SENT','DELIVERED','READ','FAILED'])[1 + (i % 6)],
       ('{"seed":true,"kind":"' || (ARRAY['confirmation','reminder','reschedule-notice'])[1 + (i % 3)] || '"}')::jsonb,
       CASE WHEN i % 6 = 0 THEN '131047' END,
       NOW() - (i * 71 % 2880) * INTERVAL '1 minute',
       NOW() - (i * 71 % 2880) * INTERVAL '1 minute'
FROM generate_series(1, 24) AS i
JOIN t_patient_master p
  ON p.id = ('00000000-0000-4000-8000-' || lpad(to_hex(3000 + (i % 18) + 1), 12, '0'))::uuid
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Handoff episodes (OPEN / ACKNOWLEDGED / CLOSED), staff alerts,
-- staff actions and per-user read markers (issues #25-#26, #37).
-- ---------------------------------------------------------------------
INSERT INTO t_handoff_episodes
    (id, clinic_id, patient_id, patient_phone, patient_name, reason,
     last_message_summary, status, opened_at, last_patient_message_at,
     escalation_count, next_escalation_at, acknowledged_at, acknowledged_by,
     closed_at, close_reason)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(430000 + i), 12, '0'))::uuid,
       p.clinic_id, p.id, p.phone_e164, p.full_name,
       (ARRAY['UNRECOGNISED_TEXT','RECEPTION_COMMAND','UNSUPPORTED_MEDIA','EMERGENCY'])[1 + (i % 4)],
       (ARRAY['Patient sent a voice note','Asked for receptionist','Sent a report photo',
              'Kal ka slot confirm karo please'])[1 + (i % 4)],
       (ARRAY['OPEN','OPEN','ACKNOWLEDGED','CLOSED','OPEN','ACKNOWLEDGED','CLOSED','CLOSED'])[i],
       NOW() - (i * 3) * INTERVAL '1 hour',
       NOW() - (i * 3 - 1) * INTERVAL '1 hour',
       CASE WHEN i IN (1, 5) THEN 1 ELSE 0 END,
       CASE WHEN i IN (1, 2, 5) THEN NOW() + INTERVAL '10 minutes' END,
       CASE WHEN i IN (3, 6) THEN NOW() - INTERVAL '1 hour' END,
       CASE WHEN i IN (3, 6) THEN 'Dev Reception' END,
       CASE WHEN i IN (4, 7, 8) THEN NOW() - INTERVAL '30 minutes' END,
       CASE WHEN i IN (4, 7, 8) THEN 'PATIENT_LEFT_HANDOFF' END
FROM generate_series(1, 8) AS i
JOIN t_patient_master p
  ON p.id = ('00000000-0000-4000-8000-' || lpad(to_hex(3000 + i * 3), 12, '0'))::uuid
ON CONFLICT DO NOTHING;

INSERT INTO t_handoff_notifications
    (id, episode_id, clinic_id, staff_contact_id, recipient_phone, kind,
     escalation_number, idempotency_key, status, attempts, sent_at)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(431000 + i), 12, '0'))::uuid,
       e.id, e.clinic_id,
       '00000000-0000-4000-8000-000000007101'::uuid, '+919800000201',
       CASE WHEN i % 4 = 0 THEN 'ESCALATION' ELSE 'INITIAL' END,
       CASE WHEN i % 4 = 0 THEN 1 ELSE 0 END,
       'dev-seed-handoff-' || i,
       (ARRAY['SENT','SENT','QUEUED','FAILED'])[1 + (i % 4)],
       CASE WHEN i % 4 = 3 THEN 2 ELSE 1 END,
       CASE WHEN i % 4 IN (0, 1) THEN NOW() - INTERVAL '1 hour' END
FROM generate_series(1, 8) AS i
JOIN t_handoff_episodes e
  ON e.id = ('00000000-0000-4000-8000-' || lpad(to_hex(430000 + i), 12, '0'))::uuid
ON CONFLICT DO NOTHING;

INSERT INTO t_handoff_staff_actions
    (id, clinic_id, session_id, episode_id, patient_phone, action, actor,
     idempotency_key, status, message_text, completed_at)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(432000 + i), 12, '0'))::uuid,
       s.clinic_id, s.id,
       ('00000000-0000-4000-8000-' || lpad(to_hex(430000 + ((i - 1) % 8) + 1), 12, '0'))::uuid,
       s.patient_phone,
       (ARRAY['TAKEOVER','STAFF_REPLY','RETURN_TO_BOT'])[1 + (i % 3)],
       'Dev Reception', 'dev-seed-action-' || i,
       (ARRAY['RECORDED','SENT','SENT'])[1 + (i % 3)],
       CASE WHEN i % 3 = 1 THEN 'Namaste, reception se bol rahe hai. Kal 10 baje aa jaiye.' END,
       NOW() - INTERVAL '45 minutes'
FROM generate_series(1, 9) AS i
JOIN t_chat_sessions s
  ON s.id = ('00000000-0000-4000-8000-' || lpad(to_hex(400000 + i), 12, '0'))::uuid
ON CONFLICT DO NOTHING;

INSERT INTO t_handoff_read_markers (episode_id, clinic_id, user_id, last_read_at)
SELECT e.id, e.clinic_id, '00000000-0000-4000-8000-000000007002'::uuid,
       NOW() - INTERVAL '20 minutes'
FROM t_handoff_episodes e
WHERE e.id IN (('00000000-0000-4000-8000-' || lpad(to_hex(430003), 12, '0'))::uuid,
                ('00000000-0000-4000-8000-' || lpad(to_hex(430006), 12, '0'))::uuid)
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Notification outbox for reschedule-required patients: initial +
-- reminder notices in sent / failed / queued / skipped states.
-- ---------------------------------------------------------------------
INSERT INTO t_notification_outbox
    (id, clinic_id, unavailability_id, appointment_id, idempotency_key,
     recipient_phone, doctor_name, appointment_date, window_start, window_end,
     status, attempts, next_attempt_at, sent_at, last_error_code, notice_kind)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(440000 + row_number() OVER (ORDER BY a.id, kind)), 12, '0'))::uuid,
       a.clinic_id,
       CASE a.doctor_id
           WHEN '00000000-0000-4000-8000-000000002001'::uuid THEN '00000000-0000-4000-8000-000000009001'::uuid
           WHEN '00000000-0000-4000-8000-000000002002'::uuid THEN '00000000-0000-4000-8000-000000009002'::uuid
           ELSE '00000000-0000-4000-8000-000000009006'::uuid END,
       a.id,
       'dev-seed-notice-' || a.id || '-' || kind,
       p.phone_e164, d.name, w.slot_date, w.start_time, w.end_time,
       (ARRAY['SENT','SENT','FAILED','QUEUED','SKIPPED'])[1 + ((hashtext(a.id::text || kind) & 2147483647) % 5)],
       1, NOW(),
       CASE WHEN (hashtext(a.id::text || kind) & 2147483647) % 5 IN (0, 1)
            THEN NOW() - INTERVAL '2 hours' END,
       CASE WHEN (hashtext(a.id::text || kind) & 2147483647) % 5 = 2 THEN '131047' END,
       kind
FROM t_appointment_master a
JOIN t_patient_master p ON p.id = a.patient_id
JOIN t_doctor_master d ON d.id = a.doctor_id
JOIN t_slot_windows w ON w.id = a.slot_window_id
CROSS JOIN unnest(ARRAY['INITIAL','REMINDER']) AS kind
WHERE a.status = 'RESCHEDULE_REQUIRED'
  AND a.id::text LIKE '00000000-0000-4000-8000-%'
  AND (kind = 'INITIAL' OR (hashtext(a.id::text) & 2147483647) % 2 = 0)
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------
-- Audit trails (unavailability, appointment, directory, auth).
-- ---------------------------------------------------------------------
INSERT INTO t_unavailability_audit_event
    (id, clinic_id, unavailability_id, event_type, actor, affected_count)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(450000 + row_number() OVER (ORDER BY u.id, ev)), 12, '0'))::uuid,
       u.clinic_id, u.id, ev, 'Dev Admin',
       CASE WHEN ev = 'NOTIFICATIONS_ENQUEUED' THEN 5 END
FROM t_doctor_unavailability u
CROSS JOIN unnest(ARRAY['CREATED','PREVIEWED','CONFIRMED','NOTIFICATIONS_ENQUEUED']) AS ev
WHERE u.id::text LIKE '00000000-0000-4000-8000-%'
  AND (u.status <> 'DRAFT' OR ev IN ('CREATED','PREVIEWED'))
ON CONFLICT DO NOTHING;

INSERT INTO t_appointment_audit_event
    (id, clinic_id, appointment_id, actor_user_id, actor_name, actor_role,
     event_type, from_status, to_status, detail)
SELECT ('00000000-0000-4000-8000-' || lpad(to_hex(460000 + row_number() OVER (ORDER BY a.id)), 12, '0'))::uuid,
       a.clinic_id, a.id, '00000000-0000-4000-8000-000000007002'::uuid,
       'Dev Reception', 'RECEPTION',
       CASE WHEN a.source IN ('WALK_IN','PORTAL') THEN 'CREATED' ELSE 'STATUS_CHANGED' END,
       CASE WHEN a.source IN ('WALK_IN','PORTAL') THEN NULL ELSE 'BOOKED_EXPECTED' END,
       a.status, 'dev seed'
FROM (SELECT * FROM t_appointment_master
      WHERE id::text LIKE '00000000-0000-4000-8000-%' ORDER BY id LIMIT 24) a
WHERE a.clinic_id = '00000000-0000-4000-8000-000000001001'::uuid
ON CONFLICT DO NOTHING;

INSERT INTO t_portal_directory_audit_event
    (id, clinic_id, actor_user_id, actor_name, actor_role, event_type, entity_id, detail)
VALUES
    ('00000000-0000-4000-8000-000000047001', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000007001', 'Dev Admin', 'ADMIN',
     'CLINIC_PROFILE_UPDATED', '00000000-0000-4000-8000-000000001001', 'fields=faq,services'),
    ('00000000-0000-4000-8000-000000047002', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000007002', 'Dev Reception', 'RECEPTION',
     'PATIENT_UPDATED', ('00000000-0000-4000-8000-' || lpad(to_hex(3001), 12, '0'))::uuid, 'fields=name,notes'),
    ('00000000-0000-4000-8000-000000047003', '00000000-0000-4000-8000-000000001001',
     NULL, NULL, 'PATIENT', 'PATIENT_OPT_OUT_CHANGED',
     ('00000000-0000-4000-8000-' || lpad(to_hex(3017), 12, '0'))::uuid, 'optedOut=true source=STOP'),
    ('00000000-0000-4000-8000-000000047004', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000007001', 'Dev Admin', 'ADMIN',
     'EXPORT_APPOINTMENTS', '00000000-0000-4000-8000-000000001001', 'rows=165')
ON CONFLICT DO NOTHING;

INSERT INTO t_clinic_auth_audit
    (id, clinic_id, user_id, actor_user_id, event_type, detail)
VALUES
    ('00000000-0000-4000-8000-000000048001', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000007001', NULL, 'LOGIN_SUCCEEDED', 'dev seed'),
    ('00000000-0000-4000-8000-000000048002', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000007002', NULL, 'LOGIN_SUCCEEDED', 'dev seed'),
    ('00000000-0000-4000-8000-000000048003', '00000000-0000-4000-8000-000000001001',
     NULL, NULL, 'LOGIN_FAILED', 'dev seed'),
    ('00000000-0000-4000-8000-000000048004', '00000000-0000-4000-8000-000000001001',
     '00000000-0000-4000-8000-000000007003',
     '00000000-0000-4000-8000-000000007001', 'USER_CREATED', 'role=DOCTOR')
ON CONFLICT DO NOTHING;

-- Raw webhook payload log examples; advance its sequence past them.
INSERT INTO t_incoming_payload_log
    (id, incoming_payload, is_payload_verified, reason, payload_received_at, payload_verified_at)
SELECT 900000 + i, ('{"seed":true,"n":' || i || '}')::bytea, i % 5 <> 0,
       CASE WHEN i % 5 = 0 THEN 'signature mismatch (dev seed)' END,
       NOW() - i * INTERVAL '1 hour', NOW() - i * INTERVAL '1 hour'
FROM generate_series(1, 5) AS i
ON CONFLICT DO NOTHING;

SELECT setval('incoming_payload_log_seq',
              greatest((SELECT coalesce(max(id), 1) FROM t_incoming_payload_log), 900005));
