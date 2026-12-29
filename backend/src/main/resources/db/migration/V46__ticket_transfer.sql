ALTER TABLE tickets ADD COLUMN transferred_at timestamptz;
CREATE TABLE ticket_transfers (
    ticket_id bigint PRIMARY KEY REFERENCES tickets(id) ON DELETE CASCADE,
    buyer_hash varchar(64) UNIQUE,
    recipient_hash varchar(64) UNIQUE,
    expires_at timestamptz NOT NULL,
    accepted_at timestamptz,
    CHECK (buyer_hash IS NOT NULL OR recipient_hash IS NOT NULL)
);
CREATE INDEX ticket_transfer_expiry ON ticket_transfers(expires_at);
