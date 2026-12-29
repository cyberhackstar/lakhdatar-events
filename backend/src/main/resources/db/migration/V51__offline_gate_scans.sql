CREATE TABLE offline_gate_leases (
    id uuid PRIMARY KEY,
    event_id bigint NOT NULL REFERENCES events(id),
    staff_id bigint NOT NULL REFERENCES users(id),
    gate varchar(80) NOT NULL,
    lane integer NOT NULL,
    lanes integer NOT NULL CHECK (lanes BETWEEN 1 AND 16 AND lane BETWEEN 1 AND lanes),
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > issued_at)
);
CREATE INDEX offline_lanes_by_event ON offline_gate_leases(event_id,expires_at);
CREATE TABLE offline_gate_receipts (
    lease_id uuid NOT NULL REFERENCES offline_gate_leases(id),
    scan_id uuid NOT NULL,
    ticket_public_id uuid NOT NULL,
    scanned_at timestamptz NOT NULL,
    synced_at timestamptz NOT NULL DEFAULT now(),
    result varchar(32) NOT NULL,
    PRIMARY KEY(lease_id,scan_id)
);
CREATE INDEX offline_receipts_by_lease ON offline_gate_receipts(lease_id,result);
