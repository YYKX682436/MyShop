-- Historical notices keep their V67 message-only behavior and all versions/receipts.
ALTER TABLE site_announcements
    ADD COLUMN show_in_messages boolean NOT NULL DEFAULT true,
    ADD COLUMN show_as_popup boolean NOT NULL DEFAULT false,
    ADD COLUMN popup_frequency varchar(16) NOT NULL DEFAULT 'ONCE',
    ADD COLUMN audience_user_ids uuid[] NOT NULL DEFAULT ARRAY[]::uuid[],
    ADD CONSTRAINT site_announcements_channel_check CHECK (show_in_messages OR show_as_popup),
    ADD CONSTRAINT site_announcements_popup_frequency_check CHECK (popup_frequency IN ('ONCE','SESSION','DAILY')),
    DROP CONSTRAINT site_announcements_audience_check,
    ADD CONSTRAINT site_announcements_audience_check CHECK (
        (audience_type IN ('ALL','LOGGED_IN') AND cardinality(audience_level_ids)=0 AND cardinality(audience_user_ids)=0)
        OR (audience_type='LEVELS' AND cardinality(audience_level_ids)>0 AND cardinality(audience_user_ids)=0)
        OR (audience_type='USERS' AND site_id IS NULL AND cardinality(audience_user_ids)>0 AND cardinality(audience_level_ids)=0)
    );
CREATE INDEX idx_site_announcements_popup ON site_announcements(site_scope,published_at DESC NULLS LAST,id DESC)
    WHERE status='PUBLISHED' AND show_as_popup;

-- Closing a popup never updates site_announcement_reads. Session frequency lives
-- in browser sessionStorage; only account/guest once and daily receipts persist.
CREATE TABLE site_announcement_popup_receipts (
    announcement_id uuid NOT NULL REFERENCES site_announcements(id),
    user_id uuid REFERENCES users(id),
    guest_token_hash bytea,
    publish_version integer NOT NULL CHECK (publish_version>0),
    period varchar(10) NOT NULL CHECK (period='ONCE' OR period ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    closed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((user_id IS NOT NULL AND guest_token_hash IS NULL) OR
           (user_id IS NULL AND guest_token_hash IS NOT NULL AND octet_length(guest_token_hash)=32))
);
CREATE UNIQUE INDEX uq_announcement_popup_user ON site_announcement_popup_receipts(announcement_id,user_id,publish_version,period)
    WHERE user_id IS NOT NULL;
CREATE UNIQUE INDEX uq_announcement_popup_guest ON site_announcement_popup_receipts(announcement_id,guest_token_hash,publish_version,period)
    WHERE guest_token_hash IS NOT NULL;
