ALTER TABLE discovery_seen_profiles
    ADD COLUMN action text NOT NULL DEFAULT 'seen'
        CHECK (action IN ('seen', 'liked', 'passed'));
