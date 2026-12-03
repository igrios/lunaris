ALTER TABLE reservations
    ADD COLUMN billing_amount NUMERIC(14, 2),
    ADD COLUMN billing_payment_partial BOOLEAN NOT NULL DEFAULT FALSE;
