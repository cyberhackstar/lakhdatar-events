-- Existing venues have no verified stage order, so leave their positions unset.
ALTER TABLE ticket_types ADD COLUMN stage_position integer
    CHECK (stage_position IS NULL OR (stage_position > 0 AND seats_per_row IS NOT NULL));
CREATE UNIQUE INDEX uq_event_stage_position ON ticket_types(event_id, stage_position)
    WHERE stage_position IS NOT NULL;
