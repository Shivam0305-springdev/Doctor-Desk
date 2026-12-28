-- Issue #59: the CREATE TABLE statement(s) from this script moved verbatim
-- into the V1__init_schema.sql baseline; only the ALTERs remain here.
-- Issue #38: clinic-portal patient directory and clinic settings.
--
--   * t_patient_master.notes — free-text reception notes on the patient
--     (not clinical notes). opted_out_at / opt_out_source record when and
--     how the patient opted out of WhatsApp messages: STOP (the patient
--     texted STOP/UNSUBSCRIBE) or PORTAL (staff toggled it). The existing
--     opted_out flag (V2) stays the single gate every outbound flow checks.
--   * t_clinic_master profile columns — address, city, contact phone/email,
--     consultation fee (paise, so money never floats), services and FAQ
--     entries (JSON text, edited as a whole list from the portal), plus
--     profile_version: a monotonic version bumped on every profile change
--     so the AI service (#27) and portal can cache the clinic context with
--     an ETag and refetch only when it changes. profile_updated_at is the
--     last change instant. The clinic display name stays t_clinic_master.name
--     and timezone stays the existing column; no second copy.
--   * t_portal_directory_audit_event — DPDP-aware audit trail for patient
--     edits, duplicate merges, opt-out changes (portal or STOP), clinic
--     profile edits and CSV exports. Rows carry ids, actor, event type and
--     a PII-free detail (field names / row counts only — never patient
--     names, phone numbers or note text), matching V9/V14/V15 practice.
--     actor_user_id is NULL for patient-initiated STOP/START events.
--   * Patient search index for the directory name/phone lookup.
--
-- Rollback (manual, as with V5-V18):
--   DROP INDEX idx_patient_clinic_name;
--   ALTER TABLE t_clinic_master DROP COLUMN profile_updated_at,
--       DROP COLUMN profile_version, DROP COLUMN faq_json,
--       DROP COLUMN services_json, DROP COLUMN consultation_fee_paise,
--       DROP COLUMN contact_email, DROP COLUMN contact_phone,
--       DROP COLUMN city, DROP COLUMN address;
--   ALTER TABLE t_patient_master DROP CONSTRAINT chk_patient_opt_out_source,
--       DROP COLUMN opt_out_source, DROP COLUMN opted_out_at, DROP COLUMN notes;

-- 1. Patient directory fields.
ALTER TABLE t_patient_master ADD COLUMN notes TEXT;
ALTER TABLE t_patient_master ADD COLUMN opted_out_at TIMESTAMPTZ;
ALTER TABLE t_patient_master ADD COLUMN opt_out_source VARCHAR(20);
ALTER TABLE t_patient_master ADD CONSTRAINT chk_patient_opt_out_source
    CHECK (opt_out_source IS NULL OR opt_out_source IN ('STOP', 'PORTAL'));

CREATE INDEX idx_patient_clinic_name
    ON t_patient_master (clinic_id, full_name);

-- 2. Clinic profile shown to patients and fed to the AI service context.
ALTER TABLE t_clinic_master ADD COLUMN address VARCHAR(500);
ALTER TABLE t_clinic_master ADD COLUMN city VARCHAR(100);
ALTER TABLE t_clinic_master ADD COLUMN contact_phone VARCHAR(20);
ALTER TABLE t_clinic_master ADD COLUMN contact_email VARCHAR(254);
ALTER TABLE t_clinic_master ADD COLUMN consultation_fee_paise BIGINT;
ALTER TABLE t_clinic_master ADD CONSTRAINT chk_clinic_consultation_fee
    CHECK (consultation_fee_paise IS NULL OR consultation_fee_paise >= 0);
ALTER TABLE t_clinic_master ADD COLUMN services_json TEXT NOT NULL DEFAULT '[]';
ALTER TABLE t_clinic_master ADD COLUMN faq_json TEXT NOT NULL DEFAULT '[]';
ALTER TABLE t_clinic_master ADD COLUMN profile_version BIGINT NOT NULL DEFAULT 1;
ALTER TABLE t_clinic_master ADD COLUMN profile_updated_at TIMESTAMPTZ;


