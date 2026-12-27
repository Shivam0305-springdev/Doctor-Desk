-- Issue #31: provenance of t_patient_master.full_name.
ALTER TABLE t_patient_master ADD COLUMN name_source VARCHAR(30);
ALTER TABLE t_patient_master ADD CONSTRAINT chk_patient_name_source
    CHECK (name_source IS NULL OR name_source IN ('WHATSAPP_PROFILE','PATIENT_CONFIRMED','STAFF_ENTERED'));
