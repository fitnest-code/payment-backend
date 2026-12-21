-- ABB Böl ödə admin list (SCRUM-314): WHERE provider = ? ORDER BY created_date DESC, and the per-status counts.
-- Also created by ddl-auto=update from Payment's @Index; CONCURRENTLY keeps writes going when run by hand.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_payments_provider_created ON payments (provider, created_date DESC);
