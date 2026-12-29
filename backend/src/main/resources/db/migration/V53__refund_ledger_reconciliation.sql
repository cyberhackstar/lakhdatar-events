-- A provider can first report a refund as completed, or a captured payment
-- can move straight to compensation in a single ORM flush.
CREATE OR REPLACE FUNCTION lakhdatar_financial_ledger_from_payment() RETURNS trigger AS $$
BEGIN
    IF NEW.status IN ('CAPTURED','COMPLETED','REFUND_PENDING','REFUNDED') AND NEW.amount_minor>0 THEN
        INSERT INTO financial_ledger_entries(public_id,entry_type,organizer_id,event_id,order_id,payment_id,amount_minor,currency,reference)
        SELECT gen_random_uuid(),'SALE',e.organizer_id,e.id,o.id,NEW.id,NEW.amount_minor,NEW.currency,'SALE-'||NEW.id
        FROM orders o JOIN events e ON e.id=o.event_id WHERE o.id=NEW.order_id
        ON CONFLICT (reference) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION lakhdatar_financial_ledger_from_refund() RETURNS trigger AS $$
BEGIN
    IF NEW.status='COMPLETED' THEN
        INSERT INTO financial_ledger_entries(public_id,entry_type,organizer_id,event_id,order_id,payment_id,refund_id,amount_minor,currency,reference)
        SELECT gen_random_uuid(),'REFUND',e.organizer_id,e.id,o.id,p.id,NEW.id,-NEW.amount_minor,p.currency,'REFUND-'||NEW.id
        FROM payments p JOIN orders o ON o.id=p.order_id JOIN events e ON e.id=o.event_id WHERE p.id=NEW.payment_id
        ON CONFLICT (reference) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ledger_payment_insert AFTER INSERT ON payments
FOR EACH ROW EXECUTE FUNCTION lakhdatar_financial_ledger_from_payment();
CREATE TRIGGER trg_ledger_refund_insert AFTER INSERT ON refunds
FOR EACH ROW EXECUTE FUNCTION lakhdatar_financial_ledger_from_refund();

-- Append missing facts only. Never rewrite existing ledger entries or transfer receipts.
INSERT INTO financial_ledger_entries(public_id,entry_type,organizer_id,event_id,order_id,payment_id,amount_minor,currency,reference)
SELECT gen_random_uuid(),'SALE',e.organizer_id,e.id,o.id,p.id,p.amount_minor,p.currency,'SALE-'||p.id
FROM payments p JOIN orders o ON o.id=p.order_id JOIN events e ON e.id=o.event_id
WHERE p.status IN ('CAPTURED','COMPLETED','REFUND_PENDING','REFUNDED')
  AND p.amount_minor>0 AND p.amount_minor=o.total_minor_units AND p.currency=o.currency
  AND NOT EXISTS (SELECT 1 FROM financial_ledger_entries l WHERE l.payment_id=p.id AND l.entry_type='SALE')
ON CONFLICT DO NOTHING;

INSERT INTO financial_ledger_entries(public_id,entry_type,organizer_id,event_id,order_id,payment_id,refund_id,amount_minor,currency,reference)
SELECT gen_random_uuid(),'REFUND',e.organizer_id,e.id,o.id,p.id,r.id,-r.amount_minor,p.currency,'REFUND-'||r.id
FROM refunds r JOIN payments p ON p.id=r.payment_id JOIN orders o ON o.id=p.order_id JOIN events e ON e.id=o.event_id
WHERE r.status='COMPLETED' AND r.amount_minor BETWEEN 1 AND p.amount_minor
  AND NOT EXISTS (SELECT 1 FROM financial_ledger_entries l WHERE l.refund_id=r.id AND l.entry_type='REFUND')
ON CONFLICT DO NOTHING;
