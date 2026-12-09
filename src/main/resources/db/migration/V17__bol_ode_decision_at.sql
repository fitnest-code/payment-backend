-- When the application entered DECLINED; the rejection cool-down counts from here.
ALTER TABLE bol_ode_applications ADD COLUMN IF NOT EXISTS decision_at TIMESTAMPTZ;
UPDATE bol_ode_applications SET decision_at = updated_at WHERE status = 'DECLINED' AND decision_at IS NULL;
