CREATE TABLE IF NOT EXISTS billing_authorization (
    subscription_id UUID NOT NULL,
    billing_cycle INTEGER NOT NULL,
    amount DECIMAL(12,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    authorization_id UUID UNIQUE,
    PRIMARY KEY (subscription_id, billing_cycle)
);
