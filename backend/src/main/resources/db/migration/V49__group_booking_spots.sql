-- An invitation never consumes inventory. Each spot links to at most one current checkout.
CREATE TABLE group_booking_spots (
    invite uuid NOT NULL,
    spot smallint NOT NULL CHECK (spot BETWEEN 1 AND 10),
    ticket_type_id bigint NOT NULL REFERENCES ticket_types(id) ON DELETE CASCADE,
    order_id bigint UNIQUE REFERENCES orders(id),
    expires_at timestamptz NOT NULL DEFAULT now() + interval '24 hours',
    PRIMARY KEY (invite,spot)
);
CREATE INDEX group_booking_expiry ON group_booking_spots(expires_at);
CREATE INDEX group_booking_type ON group_booking_spots(ticket_type_id);
