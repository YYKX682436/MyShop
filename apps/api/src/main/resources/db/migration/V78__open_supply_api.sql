CREATE SEQUENCE category_no_seq AS bigint;
ALTER TABLE product_categories ADD COLUMN category_no bigint;
WITH ranked AS (
    SELECT id, row_number() OVER (ORDER BY sort_order, id) AS n FROM product_categories
)
UPDATE product_categories c SET category_no = ranked.n FROM ranked WHERE c.id = ranked.id;
SELECT setval('category_no_seq', coalesce(max(category_no), 0) + 1, false) FROM product_categories;
ALTER SEQUENCE category_no_seq OWNED BY product_categories.category_no;
ALTER TABLE product_categories ALTER COLUMN category_no SET DEFAULT nextval('category_no_seq'),
    ALTER COLUMN category_no SET NOT NULL, ADD UNIQUE (category_no), ADD CHECK (category_no > 0);
CREATE FUNCTION prevent_category_renumber() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'category_no is immutable';
END $$;
CREATE TRIGGER immutable_category_no BEFORE UPDATE OF category_no ON product_categories
FOR EACH ROW WHEN (OLD.category_no IS DISTINCT FROM NEW.category_no) EXECUTE FUNCTION prevent_category_renumber();

-- Kayixin exposes a single type and delivery multiple for the entire product.
-- A mixture across visible upstream SKUs cannot be quoted or ordered unambiguously.
CREATE VIEW open_api_catalog_goods AS
    SELECT p.id,p.product_no,p.title,p.spec_enabled,p.sort_weight,
           CASE p.stock_mode WHEN 'CARD_KEY' THEN 1 WHEN 'SUPPLIER' THEN m.goods_type ELSE 3 END AS goods_type,
           coalesce(m.multiple,1) AS multiple,c.category_no,parent.category_no AS parent_no
    FROM products p JOIN product_categories c ON c.id=p.category_id AND c.is_deleted=0
    LEFT JOIN product_categories parent ON parent.id=c.parent_id AND parent.is_deleted=0
    LEFT JOIN LATERAL (
        SELECT min(m.goods_type) AS goods_type,min(m.multiple) AS multiple
        FROM supplier_product_mappings m LEFT JOIN product_specs s ON s.id=m.spec_id
        WHERE m.product_id=p.id AND ((NOT p.spec_enabled AND m.spec_id IS NULL)
            OR (p.spec_enabled AND s.is_visible AND s.is_deleted=0))
        HAVING min(m.goods_type)=max(m.goods_type) AND min(m.multiple)=max(m.multiple)
    ) m ON p.stock_mode='SUPPLIER'
    WHERE p.is_enabled AND p.is_deleted=0 AND (c.parent_id IS NULL OR parent.id IS NOT NULL)
      AND (NOT p.spec_enabled OR EXISTS (SELECT FROM product_specs v
           WHERE v.product_id=p.id AND v.is_deleted=0 AND v.is_visible))
      AND (p.stock_mode<>'SUPPLIER' OR m.goods_type IS NOT NULL);

CREATE TABLE open_api_credentials (
    user_id uuid PRIMARY KEY REFERENCES users(id),
    app_id text NOT NULL UNIQUE,
    encrypted_secret text NOT NULL,
    secret_suffix varchar(4) NOT NULL,
    enabled boolean NOT NULL DEFAULT false,
    ip_whitelist text NOT NULL DEFAULT '',
    last_used_at timestamptz
);
CREATE TABLE open_api_orders (
    user_id uuid NOT NULL REFERENCES open_api_credentials(user_id),
    outer_number varchar(100) NOT NULL,
    fingerprint char(64) NOT NULL,
    order_id uuid NOT NULL UNIQUE REFERENCES orders(id),
    order_no bigint NOT NULL UNIQUE,
    notify_url text,
    PRIMARY KEY(user_id, outer_number)
);
-- A card can be reclaimed and later sold again. Its public id belongs to one sale.
CREATE TABLE open_api_local_cards (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id uuid NOT NULL REFERENCES open_api_orders(order_id),
    card_key_id uuid NOT NULL,
    content_parts jsonb NOT NULL,
    UNIQUE(order_id, card_key_id)
);
CREATE VIEW open_api_cards AS
    SELECT o.user_id,o.order_id,c.id AS card_id,c.content_parts->>0 AS card_no,
           coalesce((SELECT string_agg(part,' ' ORDER BY pos) FROM jsonb_array_elements_text(c.content_parts)
                    WITH ORDINALITY AS parts(part,pos) WHERE pos>1),'') AS card_pwd,
           CASE WHEN r.id IS NULL THEN 0 ELSE 2 END AS status, '' AS result
    FROM open_api_orders o JOIN open_api_local_cards c ON c.order_id=o.order_id
    LEFT JOIN card_key_reclaims r ON r.order_id=c.order_id AND r.card_key_id=c.card_key_id
    UNION ALL
    SELECT o.user_id,o.order_id,c.id,coalesce(c.card_no,''),coalesce(c.card_pwd,''),c.card_status,coalesce(c.supplier_result,'')
    FROM open_api_orders o JOIN supplier_purchases p ON p.order_id=o.order_id
    JOIN order_items i ON i.id=p.order_item_id AND i.delivered_at IS NOT NULL
    JOIN supplier_delivery_cards c ON c.purchase_id=p.id AND c.account_id=p.account_id;

CREATE VIEW open_api_order_details AS
    SELECT m.user_id,m.order_id,m.order_no::text AS "orderNumber",m.outer_number AS "outerNumber",
           o.status AS state,o.delivered_at IS NOT NULL AS delivered,
           coalesce(p.status IN ('SUBMITTING','PROCESSING','COMPLETED'),false) AS processing,i.quantity AS count,o.actual_amount AS money,
           coalesce(i.customer_delivery_content,p.result,'') AS result,coalesce(p.start_count,'') AS "startCount",
           coalesce(p.now_count,'') AS "nowCount",coalesce(p.end_count,'') AS "endCount",
           coalesce((SELECT jsonb_agg(jsonb_build_object('id',c.card_id,'number',c.card_no,'password',c.card_pwd,
                    'state',c.status,'result',c.result) ORDER BY c.card_id)
                    FROM open_api_cards c WHERE c.order_id=m.order_id),'[]'::jsonb) AS cards
    FROM open_api_orders m JOIN orders o ON o.id=m.order_id JOIN order_items i ON i.order_id=o.id
    LEFT JOIN supplier_purchases p ON p.order_item_id=i.id;

CREATE TABLE open_api_complaints (
    req_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES open_api_orders(order_id),
    after_sale_request_id uuid NOT NULL REFERENCES after_sale_requests(id),
    notify_url text,
    fingerprint char(64) NOT NULL,
    UNIQUE(order_id,fingerprint)
);
CREATE INDEX open_api_complaint_round ON open_api_complaints(after_sale_request_id,req_id DESC);
CREATE TABLE open_api_callback_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES open_api_orders(order_id),
    complaint_id bigint REFERENCES open_api_complaints(req_id),
    event_type text NOT NULL,
    order_snapshot jsonb,
    reply text,
    message_id uuid REFERENCES after_sale_messages(id),
    state text NOT NULL DEFAULT 'PENDING',
    attempts integer NOT NULL DEFAULT 0,
    due_at timestamptz NOT NULL DEFAULT now(),
    last_error text
);
CREATE INDEX open_api_callback_due ON open_api_callback_events(due_at,id) WHERE state='PENDING';
CREATE INDEX open_api_callback_order ON open_api_callback_events(order_id,id) WHERE state='PENDING';

-- Include every fulfillment lane, including supplier reconciliation and administrative refunds.
CREATE FUNCTION queue_open_order_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM open_api_orders WHERE order_id=NEW.id AND notify_url IS NOT NULL) THEN
        INSERT INTO open_api_callback_events(order_id,event_type,order_snapshot)
          SELECT NEW.id, 'ORDER', (to_jsonb(d) - 'order_id' - 'user_id') ||
               jsonb_build_object('state',NEW.status,'delivered',NEW.delivered_at IS NOT NULL)
          FROM open_api_order_details d WHERE d.order_id=NEW.id;
    END IF;
    RETURN NEW;
END $$;
CREATE CONSTRAINT TRIGGER open_order_change AFTER UPDATE OF status ON orders
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
WHEN (NEW.status IS DISTINCT FROM OLD.status AND NEW.status IN ('DELIVERED','REFUNDED','EXPIRED','AFTER_SALE')
      OR OLD.status='AFTER_SALE' AND NEW.status='PAID') EXECUTE FUNCTION queue_open_order_change();

CREATE FUNCTION queue_open_complaint_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO open_api_callback_events(order_id,complaint_id,event_type,reply)
      SELECT order_id, req_id, NEW.status, coalesce(NEW.rejection_reason,'') FROM open_api_complaints
      WHERE after_sale_request_id=NEW.id AND notify_url IS NOT NULL ORDER BY req_id DESC LIMIT 1;
    RETURN NEW;
END $$;
CREATE TRIGGER open_complaint_change AFTER UPDATE OF status ON after_sale_requests FOR EACH ROW
WHEN (NEW.status IS DISTINCT FROM OLD.status) EXECUTE FUNCTION queue_open_complaint_change();

CREATE FUNCTION queue_open_complaint_reply() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO open_api_callback_events(order_id,complaint_id,event_type,reply,message_id)
      SELECT order_id, req_id, 'REPLY', NEW.content, NEW.id FROM open_api_complaints
      WHERE after_sale_request_id=NEW.request_id AND notify_url IS NOT NULL ORDER BY req_id DESC LIMIT 1;
    RETURN NEW;
END $$;
CREATE TRIGGER open_complaint_reply AFTER INSERT ON after_sale_messages FOR EACH ROW
WHEN (NEW.sender_type='ADMIN') EXECUTE FUNCTION queue_open_complaint_reply();
