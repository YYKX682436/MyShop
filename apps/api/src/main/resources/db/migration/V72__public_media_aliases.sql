-- Aliases reserve their names forever, including after an asset is deleted.
-- The pinned path preserves independent image variants and their MIME types.
CREATE TABLE media_public_aliases (
    filename varchar(180) PRIMARY KEY,
    asset_id uuid REFERENCES media_assets(id) ON DELETE SET NULL,
    storage_path text NOT NULL,
    UNIQUE(asset_id, storage_path),
    CHECK (filename ~ '^[A-Za-z0-9一-龥][A-Za-z0-9一-龥 _-]*\.(jpg|jpeg|png|gif|webp|bmp|avif|heic|heif|mp4|webm|mov)$')
);
CREATE UNIQUE INDEX idx_media_public_aliases_name ON media_public_aliases(lower(filename));

CREATE FUNCTION myshop_register_public_alias() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target text := coalesce(NEW.display_path, NEW.storage_path);
    stem text;
    ext text;
    candidate text;
    inserted text;
    suffix integer := 1;
BEGIN
    IF NEW.scope <> 'SHARED' OR NEW.owner_user_id IS NOT NULL OR NEW.deleted_at IS NOT NULL
       OR NEW.processing_status <> 'READY' OR target IS NULL THEN RETURN NEW; END IF;
    IF EXISTS (SELECT 1 FROM media_public_aliases WHERE asset_id=NEW.id AND storage_path=target) THEN RETURN NEW; END IF;
    -- Never derive a historical original name from its generated physical name.
    IF NEW.original_filename !~ '\.[A-Za-z0-9]+$' OR NEW.original_filename ~ '[/\\\x00-\x1f\x7f]'
       OR NEW.original_filename LIKE '%..%' OR NEW.original_filename LIKE '.%' THEN RETURN NEW; END IF;
    stem := btrim(regexp_replace(regexp_replace(NEW.original_filename, '\.[^.]+$', ''),
                  '[^A-Za-z0-9一-龥 _.-]+', '-', 'g'), ' _-.');
    IF stem ~* '^([0-9a-f]{64}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(-display|-thumb|-clear)?)$'
       OR stem ~* '^(con|prn|aux|nul|com[0-9]|lpt[0-9]|favicon|robots|sitemap|manifest|browserconfig|service-worker|sw|icon|apple-touch-icon|opengraph-image|twitter-image)$'
       THEN RETURN NEW; END IF;
    stem := replace(stem, '.', '-');
    ext := lower(substring(target from '\.([A-Za-z0-9]+)$'));
    IF ext IS NULL OR ext NOT IN ('jpg','jpeg','png','gif','webp','bmp','avif','heic','heif','mp4','webm','mov') THEN RETURN NEW; END IF;
    stem := rtrim(left(stem, 48), ' _-');
    IF stem = '' THEN RETURN NEW; END IF;
    LOOP
        candidate := stem || CASE WHEN suffix=1 THEN '' ELSE '-' || suffix END || '.' || ext;
        INSERT INTO media_public_aliases(filename,asset_id,storage_path) VALUES(candidate,NEW.id,target)
            ON CONFLICT DO NOTHING RETURNING filename INTO inserted;
        IF inserted IS NOT NULL THEN RETURN NEW; END IF;
        suffix := suffix + 1;
    END LOOP;
END $$;

CREATE TRIGGER myshop_public_alias AFTER INSERT OR UPDATE OF display_path,storage_path,processing_status
    ON media_assets FOR EACH ROW EXECUTE FUNCTION myshop_register_public_alias();

-- Stable order makes backfill naming deterministic without touching business URLs or files.
DO $$ DECLARE asset record; BEGIN
    FOR asset IN SELECT id FROM media_assets WHERE scope='SHARED' AND owner_user_id IS NULL
        AND deleted_at IS NULL AND processing_status='READY' ORDER BY created_at,id
    LOOP
        UPDATE media_assets SET display_path=display_path WHERE id=asset.id;
    END LOOP;
END $$;
