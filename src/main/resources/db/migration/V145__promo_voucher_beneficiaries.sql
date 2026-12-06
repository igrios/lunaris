ALTER TABLE promo_vouchers ADD COLUMN benefit_reason VARCHAR(120);

CREATE TABLE promo_voucher_transfers (
    voucher_id UUID NOT NULL REFERENCES promo_vouchers(id),
    transfer_order INTEGER NOT NULL,
    first_name VARCHAR(100) NOT NULL,
    last_name VARCHAR(100) NOT NULL,
    phone VARCHAR(15) NOT NULL,
    cuil VARCHAR(11) NOT NULL,
    actor VARCHAR(255) NOT NULL,
    transferred_at TIMESTAMP NOT NULL,
    PRIMARY KEY (voucher_id, transfer_order)
);
