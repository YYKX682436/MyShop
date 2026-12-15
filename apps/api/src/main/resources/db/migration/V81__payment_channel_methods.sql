ALTER TABLE payment_channels ADD COLUMN method_group_id UUID;
CREATE UNIQUE INDEX uq_payment_channel_group_type ON payment_channels(method_group_id, payment_type)
    WHERE method_group_id IS NOT NULL AND is_deleted = 0;
