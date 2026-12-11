ALTER TABLE open_api_credentials
    ADD COLUMN split_specs boolean NOT NULL DEFAULT false;

-- Product numbers and specification aliases share one positive number space.
-- Lock the sequence before checking explicit historical product numbers.
ALTER SEQUENCE product_no_sequence NO CYCLE;

DO $$
DECLARE
    max_product_no bigint := (SELECT max(product_no) FROM products);
    sequence_value bigint := (SELECT last_value FROM product_no_sequence);
BEGIN
    IF max_product_no >= sequence_value THEN
        PERFORM setval('product_no_sequence'::regclass, max_product_no, true);
    END IF;
END;
$$;

ALTER TABLE product_specs ADD COLUMN open_api_goods_no bigint;

WITH numbered_specs AS MATERIALIZED (
    SELECT s.id, nextval('product_no_sequence'::regclass) AS goods_no
    FROM product_specs s
    LEFT JOIN products p ON p.id = s.product_id
    ORDER BY p.product_no NULLS LAST, s.sort_order, s.id
)
UPDATE product_specs s
SET open_api_goods_no = n.goods_no
FROM numbered_specs n
WHERE s.id = n.id;

ALTER TABLE product_specs
    ALTER COLUMN open_api_goods_no SET DEFAULT nextval('product_no_sequence'::regclass),
    ALTER COLUMN open_api_goods_no SET NOT NULL,
    ADD CONSTRAINT product_specs_open_api_goods_no_key UNIQUE (open_api_goods_no),
    ADD CONSTRAINT product_specs_open_api_goods_no_positive CHECK (open_api_goods_no > 0);

CREATE FUNCTION prevent_spec_goods_no_update()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.open_api_goods_no IS DISTINCT FROM OLD.open_api_goods_no THEN
        RAISE EXCEPTION 'open_api_goods_no is immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_product_specs_open_api_goods_no_immutable
    BEFORE UPDATE OF open_api_goods_no ON product_specs
    FOR EACH ROW EXECUTE FUNCTION prevent_spec_goods_no_update();

-- A sellable specification can be discovered or ordered by the same public alias.
CREATE VIEW open_api_catalog_variants AS
SELECT p.id, s.open_api_goods_no AS product_no, p.product_no AS parent_product_no,
       s.id AS spec_id, p.title, s.name AS spec_name, false AS spec_enabled,
       p.sort_weight, s.sort_order AS spec_sort_order,
       CASE p.stock_mode WHEN 'CARD_KEY' THEN 1 WHEN 'SUPPLIER' THEN m.goods_type ELSE 3 END AS goods_type,
       coalesce(m.multiple,1) AS multiple, c.category_no, parent.category_no AS parent_no
FROM products p
JOIN product_specs s ON s.product_id=p.id AND s.is_visible AND s.is_deleted=0
JOIN product_categories c ON c.id=p.category_id AND c.is_deleted=0
LEFT JOIN product_categories parent ON parent.id=c.parent_id AND parent.is_deleted=0
LEFT JOIN supplier_product_mappings m ON p.stock_mode='SUPPLIER' AND m.product_id=p.id AND m.spec_id=s.id
WHERE p.is_enabled AND p.is_deleted=0 AND p.spec_enabled
  AND (c.parent_id IS NULL OR parent.id IS NOT NULL)
  AND (p.stock_mode<>'SUPPLIER' OR m.goods_type IN (1,3));
