ALTER TABLE balance_transactions DROP CONSTRAINT balance_transactions_type_check;
ALTER TABLE balance_transactions ADD CONSTRAINT balance_transactions_type_check CHECK
    (type IN ('ADMIN_ADJUSTMENT', 'RECHARGE', 'ORDER_PAYMENT', 'REFUND',
              'SUBSITE_PROFIT', 'SUBSITE_PROFIT_REVERSAL', 'SUBSITE_OPENING',
              'LEVEL_UPGRADE', 'SUBSITE_UPGRADE_PROFIT', 'WITHDRAWAL', 'WITHDRAWAL_REFUND'));
ALTER TABLE balance_transactions ADD CONSTRAINT balance_transactions_withdrawal_check CHECK (
    type NOT IN ('WITHDRAWAL', 'WITHDRAWAL_REFUND') OR (
        order_id IS NULL AND account_payment_transaction_id IS NULL
        AND delta = CASE WHEN type = 'WITHDRAWAL' THEN -amount ELSE amount END
        AND balance_after = balance_before + delta
    )
);

CREATE TABLE withdrawal_requests (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id uuid NOT NULL REFERENCES users(id),
    site_id uuid REFERENCES subsites(id),
    amount numeric(12,2) NOT NULL CHECK (amount > 0),
    payee_name varchar(50) NOT NULL CHECK (btrim(payee_name) <> ''),
    qr_storage_key varchar(255) NOT NULL CHECK (qr_storage_key LIKE 'withdrawals/%'),
    qr_content_type varchar(24) NOT NULL CHECK (qr_content_type IN ('image/jpeg','image/png','image/webp','image/gif')),
    qr_file_size bigint NOT NULL CHECK (qr_file_size BETWEEN 1 AND 10485760),
    qr_original_filename varchar(255) NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','COMPLETED','REJECTED','CANCELLED')),
    reject_reason varchar(200),
    withdraw_transaction_id uuid NOT NULL UNIQUE REFERENCES balance_transactions(id),
    refund_transaction_id uuid UNIQUE REFERENCES balance_transactions(id),
    handled_by uuid REFERENCES users(id),
    handled_at timestamp,
    created_at timestamp NOT NULL DEFAULT statement_timestamp(),
    updated_at timestamp NOT NULL DEFAULT statement_timestamp(),
    CHECK (status = 'REJECTED' OR reject_reason IS NULL),
    CHECK ((status IN ('REJECTED','CANCELLED')) = (refund_transaction_id IS NOT NULL)),
    CHECK ((status = 'PENDING' AND handled_at IS NULL AND handled_by IS NULL)
        OR (status <> 'PENDING' AND handled_at IS NOT NULL AND handled_by IS NOT NULL))
);
CREATE UNIQUE INDEX uq_withdrawal_requests_pending_user
    ON withdrawal_requests(user_id) WHERE status = 'PENDING';
CREATE INDEX idx_withdrawal_requests_status_created
    ON withdrawal_requests(status, created_at DESC, id DESC);
CREATE INDEX idx_withdrawal_requests_user_created
    ON withdrawal_requests(user_id, created_at DESC, id DESC);

ALTER TABLE support_system_events
    DROP CONSTRAINT support_system_events_source_type_check,
    DROP CONSTRAINT support_system_events_event_type_check,
    ADD CONSTRAINT support_system_events_source_type_check
        CHECK (source_type IN ('ACCOUNT_PAYMENT', 'BALANCE_TRANSACTION', 'ORDER', 'WITHDRAWAL')),
    ADD CONSTRAINT support_system_events_event_type_check CHECK (event_type IN (
        'RECHARGE_CREDITED', 'LEVEL_UPGRADE_COMPLETED', 'LEVEL_UPGRADE_RECOVERED',
        'BALANCE_ADJUSTMENT', 'ORDER_DELIVERED',
        'WITHDRAWAL_SUBMITTED', 'WITHDRAWAL_COMPLETED', 'WITHDRAWAL_REJECTED')),
    ADD COLUMN withdrawal_id uuid REFERENCES withdrawal_requests(id),
    ADD COLUMN reject_reason varchar(200),
    ADD CONSTRAINT support_system_events_withdrawal_check CHECK (
        (source_type = 'WITHDRAWAL') = (withdrawal_id IS NOT NULL)
        AND (source_type = 'WITHDRAWAL') = (event_type IN ('WITHDRAWAL_SUBMITTED','WITHDRAWAL_COMPLETED','WITHDRAWAL_REJECTED'))
        AND (event_type = 'WITHDRAWAL_REJECTED' OR reject_reason IS NULL)
    );
CREATE UNIQUE INDEX uq_support_system_events_withdrawal_type
    ON support_system_events(withdrawal_id, event_type) WHERE withdrawal_id IS NOT NULL;

CREATE OR REPLACE FUNCTION support_system_event_activity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO support_activity(conversation_id, source_type, source_id, happened_at,
                                 notify_customer, notify_admin)
    VALUES (NEW.conversation_id, 'SYSTEM_RESULT', NEW.id, NEW.happened_at,
            NEW.event_type <> 'WITHDRAWAL_SUBMITTED',
            NEW.event_type NOT IN ('WITHDRAWAL_COMPLETED','WITHDRAWAL_REJECTED'))
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END $$;

CREATE FUNCTION support_withdrawal_event() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    result_type varchar(32);
    event_source uuid;
    ledger_id uuid;
    ledger_direction varchar(8) := 'NONE';
    root_id uuid;
BEGIN
    IF TG_OP = 'INSERT' THEN
        result_type := 'WITHDRAWAL_SUBMITTED';
        -- The debit and the terminal result have distinct source IDs.
        event_source := NEW.withdraw_transaction_id;
        ledger_id := NEW.withdraw_transaction_id;
        ledger_direction := 'DEBIT';
        root_id := support_ensure_customer_root(NEW.site_id, NEW.user_id);
    ELSIF OLD.status = 'PENDING' AND NEW.status IN ('COMPLETED', 'REJECTED') THEN
        event_source := NEW.id;
        result_type := CASE WHEN NEW.status = 'COMPLETED' THEN 'WITHDRAWAL_COMPLETED'
                            ELSE 'WITHDRAWAL_REJECTED' END;
        IF NEW.status = 'REJECTED' THEN
            ledger_id := NEW.refund_transaction_id;
            ledger_direction := 'CREDIT';
        END IF;
        SELECT conversation_id INTO STRICT root_id FROM support_system_events
            WHERE withdrawal_id = NEW.id AND event_type = 'WITHDRAWAL_SUBMITTED';
    ELSE
        RETURN NEW;
    END IF;
    INSERT INTO support_system_events(source_type, source_id, event_type, conversation_id,
        user_id, site_id, amount, direction, balance_transaction_id, balance_after, happened_at,
        withdrawal_id, reject_reason)
    VALUES ('WITHDRAWAL', event_source, result_type, root_id,
        NEW.user_id, NEW.site_id, NEW.amount, ledger_direction, ledger_id,
        (SELECT balance_after FROM balance_transactions WHERE id = ledger_id),
        coalesce(NEW.handled_at, NEW.created_at), NEW.id, NEW.reject_reason);
    RETURN NEW;
END $$;
CREATE TRIGGER support_withdrawal_event AFTER INSERT OR UPDATE OF status ON withdrawal_requests
    FOR EACH ROW EXECUTE FUNCTION support_withdrawal_event();

INSERT INTO site_configs(config_key, config_value, config_group)
VALUES ('withdrawal_enabled', 'true', 'finance'),
       ('withdrawal_min_amount', '1.00', 'finance'),
       ('withdrawal_max_amount', '5000.00', 'finance');
