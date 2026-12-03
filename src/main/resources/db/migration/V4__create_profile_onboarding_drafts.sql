CREATE TABLE profile_onboarding_drafts (
    profile_id uuid PRIMARY KEY REFERENCES profiles(id),
    answers jsonb NOT NULL DEFAULT '{}'::jsonb,
    current_step integer NOT NULL DEFAULT 0 CHECK (current_step >= 0),
    updated_at timestamptz NOT NULL DEFAULT now()
);
