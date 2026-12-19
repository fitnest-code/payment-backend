-- Customer payment history (admin, app) filters by user and sorts newest first.
CREATE INDEX IF NOT EXISTS idx_payments_user_created ON payments (user_id, created_date DESC);
