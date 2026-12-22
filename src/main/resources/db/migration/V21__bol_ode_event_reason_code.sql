-- Böl ödə customer cancel: the chosen reason (SCRUM-309). Nullable, so the running version is not affected.
ALTER TABLE bol_ode_application_events ADD COLUMN IF NOT EXISTS reason_code VARCHAR(32);
