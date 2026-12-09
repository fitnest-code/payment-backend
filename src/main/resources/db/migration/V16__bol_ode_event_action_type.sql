-- Audit log: typed actions (STATUS_CHANGE, SUBSCRIPTION_ASSIGNED, REOPEN, ...) and a free-text reason (reopen).
ALTER TABLE bol_ode_application_events ADD COLUMN IF NOT EXISTS action_type VARCHAR(32);
ALTER TABLE bol_ode_application_events ADD COLUMN IF NOT EXISTS reason TEXT;
