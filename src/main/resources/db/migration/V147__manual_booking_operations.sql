-- Los borradores anteriores mantienen la clave única por teléfono de V136.
CREATE TABLE IF NOT EXISTS manual_booking_operations (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL UNIQUE,
    idempotency_key UUID NOT NULL UNIQUE,
    source_phone VARCHAR(255),
    operation_identity VARCHAR(255),
    content TEXT,
    request_hash VARCHAR(255),
    result_id UUID
);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_index i
        JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
        WHERE i.indrelid = 'reservations'::regclass AND a.attname = 'booking_group_code'
          AND i.indisvalid AND i.indpred IS NULL
    ) THEN
        CREATE INDEX IF NOT EXISTS idx_reservations_booking_group_lookup
            ON reservations (booking_group_code);
    END IF;
END $$;
