ALTER TABLE ticket_types
  ADD COLUMN early_price_minor bigint,
  ADD COLUMN early_ends_at timestamptz,
  ADD CONSTRAINT chk_early_price CHECK (
    (early_price_minor IS NULL AND early_ends_at IS NULL) OR
    (early_price_minor IS NOT NULL AND early_ends_at IS NOT NULL
      AND early_price_minor >= 100 AND early_price_minor < price_minor_units)
  );
