-- Align action_type names with the PO audit table.
UPDATE bol_ode_application_events SET action_type='STATUS_CHANGED' WHERE action_type='STATUS_CHANGE';
UPDATE bol_ode_application_events SET action_type='REOPENED' WHERE action_type='REOPEN';
