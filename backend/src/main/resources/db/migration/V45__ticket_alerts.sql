CREATE TABLE ticket_alerts (
    token uuid PRIMARY KEY,
    ticket_type_id bigint NOT NULL REFERENCES ticket_types(id) ON DELETE CASCADE,
    email varchar(254) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    confirmed boolean NOT NULL DEFAULT false,
    next_attempt timestamptz DEFAULT now(),
    attempts int NOT NULL DEFAULT 0,
    UNIQUE(ticket_type_id, email)
);
CREATE INDEX ticket_alert_due ON ticket_alerts(next_attempt) WHERE next_attempt IS NOT NULL;
CREATE INDEX ticket_alert_expiry ON ticket_alerts(created_at) WHERE NOT confirmed;
