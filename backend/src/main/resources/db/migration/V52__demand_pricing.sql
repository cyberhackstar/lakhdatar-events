ALTER TABLE ticket_types
    ADD COLUMN step_at integer,
    ADD COLUMN step_price bigint,
    ADD COLUMN cap_at integer,
    ADD COLUMN cap_price bigint,
    ADD CONSTRAINT valid_demand_prices CHECK (
        num_nonnulls(step_at,step_price,cap_at,cap_price)=0 OR
        (num_nonnulls(step_at,step_price,cap_at,cap_price)=4 AND
         step_at BETWEEN 1 AND 98 AND cap_at BETWEEN step_at+1 AND 99 AND
         step_price>price_minor_units AND cap_price>step_price AND cap_price<=1000000000)
    );

-- Log the inventory schedule separately from temporary early-bird and coupon discounts.
CREATE TABLE demand_price_history (
    id bigserial PRIMARY KEY,
    ticket_type_id bigint NOT NULL REFERENCES ticket_types(id) ON DELETE CASCADE,
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    reason varchar(16) NOT NULL,
    sold integer NOT NULL,
    capacity integer NOT NULL,
    price_minor bigint NOT NULL,
    base_minor bigint NOT NULL,
    step_at integer, step_price bigint, cap_at integer, cap_price bigint
);
CREATE INDEX demand_history_by_section ON demand_price_history(ticket_type_id,id DESC);

CREATE FUNCTION demand_band(sold integer, capacity integer, first_at integer, last_at integer)
RETURNS integer LANGUAGE SQL IMMUTABLE AS $$
    SELECT CASE WHEN sold::bigint*100>=capacity::bigint*last_at THEN 2
                WHEN sold::bigint*100>=capacity::bigint*first_at THEN 1 ELSE 0 END
$$;

CREATE FUNCTION record_demand_price() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    band integer;
    reason_code text;
BEGIN
    IF OLD.step_at IS NULL AND NEW.step_at IS NULL THEN RETURN NEW; END IF;
    band := demand_band(NEW.sold_quantity,NEW.total_quantity,NEW.step_at,NEW.cap_at);
    IF NEW.step_at IS NULL THEN reason_code := 'DISABLED';
    ELSIF (OLD.price_minor_units,OLD.step_at,OLD.step_price,OLD.cap_at,OLD.cap_price,OLD.total_quantity)
        IS DISTINCT FROM (NEW.price_minor_units,NEW.step_at,NEW.step_price,NEW.cap_at,NEW.cap_price,NEW.total_quantity)
        THEN reason_code := 'RULE';
    ELSIF band<>demand_band(OLD.sold_quantity,OLD.total_quantity,OLD.step_at,OLD.cap_at)
        THEN reason_code := 'INVENTORY';
    ELSE RETURN NEW;
    END IF;
    INSERT INTO demand_price_history(ticket_type_id,reason,sold,capacity,price_minor,base_minor,step_at,step_price,cap_at,cap_price)
    VALUES (NEW.id,reason_code,NEW.sold_quantity,NEW.total_quantity,
        CASE band WHEN 2 THEN NEW.cap_price WHEN 1 THEN NEW.step_price ELSE NEW.price_minor_units END,
        NEW.price_minor_units,NEW.step_at,NEW.step_price,NEW.cap_at,NEW.cap_price);
    RETURN NEW;
END;
$$;
CREATE TRIGGER record_demand_price_change AFTER UPDATE ON ticket_types
FOR EACH ROW EXECUTE FUNCTION record_demand_price();
