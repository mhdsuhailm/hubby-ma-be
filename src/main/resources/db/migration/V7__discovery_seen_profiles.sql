CREATE TABLE discovery_seen_profiles (
    viewer_profile_id uuid NOT NULL REFERENCES profiles(id),
    suggested_profile_id uuid NOT NULL REFERENCES profiles(id),
    first_seen_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (viewer_profile_id, suggested_profile_id),
    CHECK (viewer_profile_id <> suggested_profile_id)
);

CREATE INDEX discovery_seen_viewer_idx ON discovery_seen_profiles(viewer_profile_id, first_seen_at DESC);
