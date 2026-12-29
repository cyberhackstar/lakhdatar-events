-- Checkout recovery and section revenue use different leading keys.
CREATE INDEX idx_items_order_lookup ON order_items(order_id);
CREATE INDEX idx_items_section_sales ON order_items(ticket_type_id,order_id)
    INCLUDE (unit_price_minor,quantity,subtotal_minor);
-- Attendance is grouped per gate on every active scanner.
CREATE INDEX idx_admitted_by_gate ON ticket_checkins(event_id,gate) WHERE result='ACCEPTED';
