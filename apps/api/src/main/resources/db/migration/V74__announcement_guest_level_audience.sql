ALTER TABLE site_announcements
    ADD COLUMN audience_include_guests boolean NOT NULL DEFAULT false,
    DROP CONSTRAINT site_announcements_audience_check,
    ADD CONSTRAINT site_announcements_audience_check CHECK (
        (audience_type IN ('ALL','LOGGED_IN') AND NOT audience_include_guests AND cardinality(audience_level_ids)=0 AND cardinality(audience_user_ids)=0)
        OR (audience_type='LEVELS' AND (cardinality(audience_level_ids)>0 OR audience_include_guests) AND cardinality(audience_user_ids)=0)
        OR (audience_type='USERS' AND NOT audience_include_guests AND site_id IS NULL AND cardinality(audience_user_ids)>0 AND cardinality(audience_level_ids)=0)
    );
