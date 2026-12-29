-- Percentage in basis points. A missing row means no agreement has been entered.
CREATE TABLE event_commissions (
    event_id bigint PRIMARY KEY REFERENCES events(id),
    rate_bps integer NOT NULL CHECK (rate_bps BETWEEN 0 AND 10000),
    updated_by bigint NOT NULL REFERENCES users(id),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- One full external transfer per event. Preserve the calculation even after late refunds.
CREATE TABLE organizer_payouts (
    event_id bigint PRIMARY KEY REFERENCES events(id),
    reference varchar(80) UNIQUE NOT NULL,
    gross_minor bigint NOT NULL,
    refunds_minor bigint NOT NULL CHECK (refunds_minor >= 0),
    rate_bps integer NOT NULL CHECK (rate_bps BETWEEN 0 AND 10000),
    commission_minor bigint NOT NULL CHECK (commission_minor >= 0),
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    currency varchar(8) NOT NULL,
    recorded_by bigint NOT NULL REFERENCES users(id),
    recorded_at timestamptz NOT NULL DEFAULT now(),
    CHECK (amount_minor = gross_minor - refunds_minor - commission_minor)
);
CREATE TRIGGER immutable_organizer_payouts BEFORE UPDATE OR DELETE ON organizer_payouts
FOR EACH ROW EXECUTE FUNCTION lakhdatar_financial_ledger_immutable();

-- Collapse refunds before joining payments so multiple refunds never multiply a sale.
CREATE VIEW event_payment_reconciliation AS
SELECT x.event_id,
       sum(x.captured)::bigint AS gross,
       sum(x.refunded)::bigint AS refunded,
       count(*) FILTER (WHERE x.pending) AS pending,
       count(*) FILTER (WHERE x.mismatch OR x.refunded>x.captured) AS discrepancies
FROM (
    SELECT o.event_id,
        CASE WHEN p.status IN ('CAPTURED','COMPLETED','REFUND_PENDING','REFUNDED')
             THEN p.amount_minor ELSE 0 END AS captured,
        coalesce(r.total,0) AS refunded,
        (p.status IN ('AUTHORIZED','REFUND_PENDING','CAPTURED')
            OR (p.status IN ('CREATED','PENDING','PAYMENT_INITIATED') AND o.status IN ('CREATED','AWAITING_PAYMENT'))
            OR r.unresolved IS TRUE) AS pending,
        (p.currency<>e.currency OR p.amount_minor<>o.total_minor_units OR p.currency<>o.currency
            OR (p.status='REFUNDED' AND coalesce(r.total,0)<>p.amount_minor)
            OR (p.status='COMPLETED' AND o.status<>'CONFIRMED' AND coalesce(r.total,0)<p.amount_minor)
            OR (p.status IN ('CAPTURED','COMPLETED','REFUND_PENDING','REFUNDED'))<>(s.id IS NOT NULL)
            OR (s.id IS NOT NULL AND (s.amount_minor<>p.amount_minor OR s.currency<>p.currency
                OR s.event_id<>e.id OR s.organizer_id<>e.organizer_id OR s.order_id<>o.id))
            OR r.mismatch IS TRUE) AS mismatch
    FROM orders o JOIN events e ON e.id=o.event_id JOIN payments p ON p.order_id=o.id
    LEFT JOIN financial_ledger_entries s ON s.payment_id=p.id AND s.entry_type='SALE'
    LEFT JOIN LATERAL (
        SELECT sum(f.amount_minor) FILTER (WHERE f.status='COMPLETED') AS total,
            bool_or(f.status IN ('REQUESTED','PROCESSING') OR f.manual_review_required) AS unresolved,
            bool_or((f.status='COMPLETED')<>(l.id IS NOT NULL) OR
                (l.id IS NOT NULL AND (l.amount_minor<>-f.amount_minor OR l.currency<>p.currency
                 OR l.payment_id IS DISTINCT FROM p.id OR l.event_id<>e.id OR l.order_id<>o.id
                 OR l.organizer_id<>e.organizer_id))) AS mismatch
        FROM refunds f LEFT JOIN financial_ledger_entries l ON l.refund_id=f.id AND l.entry_type='REFUND'
        WHERE f.payment_id=p.id
    ) r ON true
) x GROUP BY x.event_id;
