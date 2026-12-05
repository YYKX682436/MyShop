LOCK TABLE orders IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM orders WHERE is_risk_flagged) THEN
        RAISE EXCEPTION 'Review flagged orders before retiring supplier purchase and refund holds';
    END IF;
END $$;
ALTER TABLE orders DROP COLUMN is_risk_flagged;
DELETE FROM site_configs WHERE config_key = 'custom_css';
