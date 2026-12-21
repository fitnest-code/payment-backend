-- ABB BNPL ("ABB Böl ödə") status history, shown in the admin detail (SCRUM-314).
-- Append-only: creation, status changes (callback / scheduled check), manual refreshes and reversals.
CREATE TABLE IF NOT EXISTS abb_bnpl_status_events (
    id BIGSERIAL PRIMARY KEY,
    payment_id BIGINT NOT NULL,
    reference VARCHAR(128),
    action_type VARCHAR(32) NOT NULL,
    source VARCHAR(32) NOT NULL,
    actor_user_id BIGINT,
    from_abb_status VARCHAR(32),
    to_abb_status VARCHAR(32),
    from_payment_status VARCHAR(32),
    to_payment_status VARCHAR(32),
    amount NUMERIC(12, 2),
    message TEXT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_abb_bnpl_events_payment ON abb_bnpl_status_events(payment_id, created_at);
