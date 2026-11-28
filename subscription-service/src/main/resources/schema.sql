CREATE TABLE IF NOT EXISTS plan (
    id UUID PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    description VARCHAR(500) NOT NULL,
    amount DECIMAL(12,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    billing_interval_seconds INTEGER NOT NULL,
    retired BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE TABLE IF NOT EXISTS subscription (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL,
    plan_id UUID NOT NULL REFERENCES plan(id),
    amount DECIMAL(12,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    billing_interval_seconds INTEGER NOT NULL,
    lifecycle_status VARCHAR(12) NOT NULL,
    current_period_start TIMESTAMP(6) WITH TIME ZONE,
    current_period_end TIMESTAMP(6) WITH TIME ZONE,
    auto_renew BOOLEAN NOT NULL,
    payment_method VARCHAR(20) NOT NULL,
    cancelled_at TIMESTAMP(6) WITH TIME ZONE,
    next_billing_cycle INTEGER NOT NULL DEFAULT 0,
    pending_attempt_id UUID,
    UNIQUE (owner_id, plan_id)
);

ALTER TABLE subscription ADD COLUMN IF NOT EXISTS automatic_attempt_period_end TIMESTAMP(6) WITH TIME ZONE;

CREATE INDEX IF NOT EXISTS subscription_due ON subscription (lifecycle_status, current_period_end);

CREATE TABLE IF NOT EXISTS billing_attempt (
    id UUID PRIMARY KEY,
    subscription_id UUID NOT NULL REFERENCES subscription(id),
    payment_method VARCHAR(20) NOT NULL,
    outcome VARCHAR(8) NOT NULL CHECK (outcome IN ('PENDING', 'APPROVED', 'DECLINED')),
    authorization_id UUID
);
