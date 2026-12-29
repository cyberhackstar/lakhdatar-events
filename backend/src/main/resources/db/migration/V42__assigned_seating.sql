-- Null keeps existing ticket tiers and orders on general admission.
ALTER TABLE ticket_types ADD COLUMN seats_per_row integer,
    ADD CONSTRAINT valid_seat_layout CHECK (seats_per_row IS NULL OR
        (seats_per_row BETWEEN 1 AND 36 AND total_quantity BETWEEN 1 AND 26 * seats_per_row));
CREATE UNIQUE INDEX uq_seated_section ON ticket_types(event_id, lower(trim(name)))
    WHERE seats_per_row IS NOT NULL;

-- Store the selected labels on the existing hold so every expiry and cancellation
-- path releases them atomically with the quantity. A confirmed hold keeps its labels.
ALTER TABLE ticket_reservations ADD COLUMN seat_labels text,
    ADD CONSTRAINT valid_seat_count CHECK (seat_labels IS NULL OR
        (seat_labels ~ '^[A-Z][1-9][0-9]?(,[A-Z][1-9][0-9]?)*$'
        AND cardinality(string_to_array(seat_labels, ',')) = quantity));
CREATE INDEX idx_active_seats ON ticket_reservations(ticket_type_id, status)
    WHERE seat_labels IS NOT NULL;
ALTER TABLE tickets ADD COLUMN seat_label varchar(3);
CREATE UNIQUE INDEX uq_issued_seat ON tickets(ticket_type_id, seat_label)
    WHERE seat_label IS NOT NULL;
