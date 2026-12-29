CREATE TABLE event_offers (
    event_id bigint PRIMARY KEY REFERENCES events(id) ON DELETE CASCADE,
    code varchar(32) NOT NULL CHECK (code ~ '^[A-Z0-9_-]{4,32}$'),
    percent_off integer NOT NULL CHECK (percent_off BETWEEN 1 AND 90),
    minimum_minor bigint NOT NULL CHECK (minimum_minor >= 0),
    expires_at timestamptz NOT NULL
);
ALTER TABLE orders ADD COLUMN offer_code varchar(32),
    ADD COLUMN discount_minor bigint NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_order_discount CHECK (
        (offer_code IS NULL AND discount_minor = 0) OR
        (offer_code IS NOT NULL AND discount_minor > 0 AND total_minor_units > 0));
CREATE INDEX idx_orders_offer ON orders(event_id, offer_code) WHERE offer_code IS NOT NULL;
