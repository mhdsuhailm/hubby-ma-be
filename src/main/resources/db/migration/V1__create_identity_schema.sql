-- Hubby PostgreSQL foundation
--
-- REVIEW CHANGELOG (each item is tagged FIX-n where it is applied below):
--  FIX-1  Erasure-compatible phone constraints on users/profiles (live rows still require valid E.164)
--  FIX-2  chat_messages: system messages may have no sender
--  FIX-3  whatsapp_sessions: profile_id nullable (WhatsApp-first registration) + one active session per phone
--  FIX-4  interests.viewed_at (Delivered -> Viewed status)
--  FIX-5  photo_expiry_tracking: 14-day and 1-day reminder columns
--  FIX-6  profiles: is_discoverable can only be true for active, verified, non-deleted profiles
--  FIX-7  subscriptions: at most one live subscription per profile
--  FIX-8  payment_transactions: idempotency_key NOT NULL, unique provider order/payment ids, pending-poll index
--  FIX-9  webhook_events (provider event de-duplication) and shedlock (scheduled-job locking)
--  FIX-10 platform_appeals: reviewer/resolver cannot be the original decision-maker
--  FIX-11 partner_preferences.hard_preference_fields restricted to a closed set of names
--  FIX-12 TRUNCATE blocked on audit_logs and consent_records
--  FIX-13 notification_preferences added to the updated_at trigger list
--  FIX-14 subscription_plans.provider_plan_id (Razorpay plan reference)
--  FIX-15 detective_reports: per-report key reference, 12-month expiry, deleted_at
--  FIX-16 user_reports: reference number + server-side evidence snapshot
--  FIX-17 profile_background: caste + religion_details jsonb (sect/madhhab/prayer/manglik/rasi/nakshatra/gothram)
--  FIX-18 FKs from reviewer/moderator columns to admin_users (same database now)
--  FIX-19 Hot-path indexes and one-approved/one-pending photo per mandatory slot
--  FIX-20 pgcrypto removed (gen_random_uuid() is built in since PostgreSQL 13)
--
-- Single initial migration. Replace the unexecuted V1 file with this file.
-- Do not rerun on a database where this migration has already succeeded.
-- App/service requirements: expire pending registrations, enforce account deletion workflow, and clear identity fields only after erasure approval.
-- PostgreSQL 15+; application authorization is enforced by Spring Security.
-- S3 object keys are stored here; never store public media URLs or plaintext secrets.

-- FIX-20: pgcrypto not required; gen_random_uuid() is built in since PostgreSQL 13.

DO $$ BEGIN
  CREATE TYPE gender_type AS ENUM ('male','female');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE marital_status_type AS ENUM ('never_married','divorced','widowed','awaiting_divorce');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE verification_status_type AS ENUM ('unverified','pending','verified','rejected','photo_expired');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE photo_slot_type AS ENUM ('close_up','full_body','general');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE photo_moderation_status AS ENUM ('pending','approved','rejected','flagged');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE kyc_status_type AS ENUM ('not_started','submitted','under_review','approved','rejected','resubmission_required');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE kyc_id_type AS ENUM ('aadhaar','passport','driving_licence','pan_card','oci_card','voter_id');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE interest_status_type AS ENUM ('pending','accepted','declined','withdrawn','expired');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE match_status_type AS ENUM ('active','archived','blocked','closed');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE message_type AS ENUM ('text','photo','voice_note','system','call_event','meeting_card');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE call_type AS ENUM ('audio','video');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE call_status AS ENUM ('initiated','ringing','connected','ended','missed','declined','failed');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE meeting_mode AS ENUM ('online','in_person');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE meeting_status AS ENUM ('proposed','confirmed','cancelled','rescheduled','completed');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE subscription_tier AS ENUM ('free','premium','premium_plus');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE subscription_status AS ENUM ('active','cancelled','expired','past_due','paused');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE payment_status AS ENUM ('initiated','pending','completed','failed','refunded','partially_refunded');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE payment_type AS ENUM ('subscription','detective_check','marketplace_booking');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE detective_check_type AS ENUM ('employment','education','marital_status','criminal_record','address','bundle');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE detective_request_status AS ENUM ('payment_pending','submitted','in_progress','completed','failed','refunded');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE admin_role_type AS ENUM ('super_admin','content_moderator','support_agent','finance_admin');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE data_region AS ENUM ('in','ae','sg','eu','us');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE family_role AS ENUM ('parent','guardian','sibling','wali','chaperone');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE report_reason AS ENUM ('fake_profile','already_married','offensive_content','spam','scam','harassment','other');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE vendor_category AS ENUM ('venue','catering','photography','transportation','event_management','bridal_styling','entertainment','honeymoon','jewellery','officiant','other');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;
DO $$ BEGIN
  CREATE TYPE booking_status AS ENUM ('pending','confirmed','completed','cancelled','disputed');
EXCEPTION WHEN duplicate_object THEN NULL; END $$;

CREATE OR REPLACE FUNCTION set_updated_at() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN NEW.updated_at = now(); RETURN NEW; END $$;

-- Authentication: phone is mandatory; email is optional. Passwords and OTPs are hashes only.
-- Identity policy: phone/email remain reserved while an account is soft-deleted or erasure is pending.
-- The approved erasure workflow must clear users.phone_e164/users.email AND the matching profiles fields
-- in one transaction; only then do the unique indexes release those identifiers.
CREATE TABLE users (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  phone_e164 varchar(16),  -- FIX-1: nullable only after erasure (see CHECK); uniqueness is a partial index below
  email varchar(320),
  password_hash text,
  phone_verified_at timestamptz,
  firebase_uid varchar(128) UNIQUE,
  email_verified_at timestamptz,
  account_status text NOT NULL DEFAULT 'pending' CHECK (account_status IN ('pending','active','suspended','closed')),
  data_region data_region NOT NULL DEFAULT 'in',
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  deleted_at timestamptz,
  CONSTRAINT users_phone_e164_ck CHECK (deleted_at IS NOT NULL OR COALESCE(phone_e164 ~ '^\+[1-9][0-9]{7,14}$', false)),
  CONSTRAINT users_email_lower_ck CHECK (email IS NULL OR email = lower(email))
);
CREATE UNIQUE INDEX users_phone_reserved_uq ON users(phone_e164) WHERE phone_e164 IS NOT NULL; -- retained until approved erasure clears it
CREATE UNIQUE INDEX users_email_reserved_uq ON users(email) WHERE email IS NOT NULL; -- retained until approved erasure clears it
CREATE TABLE pending_registrations (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  full_name varchar(160) NOT NULL,
  phone_e164 varchar(16) NOT NULL,
  email varchar(320),
  password_hash text NOT NULL,
  phone_verified_at timestamptz,
  email_verified_at timestamptz,
  terms_version varchar(40) NOT NULL,
  terms_accepted_at timestamptz NOT NULL,
  privacy_version varchar(40) NOT NULL,
  privacy_accepted_at timestamptz NOT NULL,
  data_region data_region NOT NULL DEFAULT 'in',
  expires_at timestamptz NOT NULL,
  completed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT pending_phone_e164_ck CHECK (phone_e164 ~ '^\+[1-9][0-9]{7,14}$'),
  CONSTRAINT pending_email_lower_ck CHECK (email IS NULL OR email = lower(email))
);
CREATE UNIQUE INDEX pending_reg_phone_active_uq ON pending_registrations(phone_e164) WHERE completed_at IS NULL;
CREATE UNIQUE INDEX pending_reg_email_active_uq ON pending_registrations(email) WHERE email IS NOT NULL AND completed_at IS NULL;
CREATE TABLE otp_verifications (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  pending_registration_id uuid REFERENCES pending_registrations(id),
  user_id uuid REFERENCES users(id),
  destination varchar(320) NOT NULL,
  destination_type text NOT NULL DEFAULT 'email' CHECK (destination_type = 'email'),
  purpose text NOT NULL CHECK (purpose IN ('registration','change_email','password_reset')),
  otp_hash text NOT NULL,
  expires_at timestamptz NOT NULL,
  attempts smallint NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 10),
  consumed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  CHECK (pending_registration_id IS NOT NULL OR user_id IS NOT NULL)
);
CREATE INDEX otp_destination_created_idx ON otp_verifications(destination_type,destination,purpose,created_at DESC);
CREATE INDEX otp_expiry_idx ON otp_verifications(expires_at) WHERE consumed_at IS NULL;
CREATE TABLE user_sessions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id uuid NOT NULL REFERENCES users(id),
  refresh_token_hash text NOT NULL UNIQUE,
  device_id uuid,
  ip_address_masked text,
  user_agent text,
  expires_at timestamptz NOT NULL,
  revoked_at timestamptz,
  last_used_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX user_sessions_user_active_idx ON user_sessions(user_id,expires_at) WHERE revoked_at IS NULL;
CREATE TABLE profiles (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id uuid NOT NULL UNIQUE REFERENCES users(id),
  full_name varchar(160) NOT NULL,
  gender gender_type,
  date_of_birth date,
  phone_number varchar(16),  -- FIX-1: nullable only after erasure (see CHECK)
  email varchar(320),
  data_region data_region NOT NULL DEFAULT 'in',
  verification_status verification_status_type NOT NULL DEFAULT 'unverified',
  profile_completion_pct smallint NOT NULL DEFAULT 0 CHECK (profile_completion_pct BETWEEN 0 AND 100),
  is_active boolean NOT NULL DEFAULT true,
  is_discoverable boolean NOT NULL DEFAULT false,
  managed_by uuid REFERENCES users(id),
  owner_consent_given boolean NOT NULL DEFAULT false,
  subscription_tier subscription_tier NOT NULL DEFAULT 'free',
  last_active_at timestamptz,
  t_and_c_version varchar(40) NOT NULL,
  t_and_c_accepted_at timestamptz NOT NULL,
  privacy_version varchar(40) NOT NULL,
  privacy_accepted_at timestamptz NOT NULL,
  background_check_consent boolean NOT NULL DEFAULT false,
  deleted_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  CHECK (deleted_at IS NOT NULL OR COALESCE(phone_number ~ '^\+[1-9][0-9]{7,14}$', false)),  -- FIX-1
  CHECK (email IS NULL OR email = lower(email)),
  CHECK ((gender IS NULL AND date_of_birth IS NULL) OR (gender IS NOT NULL AND date_of_birth IS NOT NULL)),
  CHECK (managed_by IS NULL OR managed_by <> user_id),
  CHECK (NOT is_discoverable OR (is_active AND verification_status = 'verified' AND deleted_at IS NULL))  -- FIX-6
);
CREATE UNIQUE INDEX profiles_phone_reserved_uq ON profiles(phone_number) WHERE phone_number IS NOT NULL; -- mirror retained until erasure
CREATE UNIQUE INDEX profiles_email_reserved_uq ON profiles(email) WHERE email IS NOT NULL; -- mirror retained until erasure
CREATE INDEX profiles_discovery_idx ON profiles(gender,verification_status,data_region,profile_completion_pct) WHERE is_active AND is_discoverable AND deleted_at IS NULL;
CREATE INDEX profiles_managed_by_idx ON profiles(managed_by) WHERE managed_by IS NOT NULL;
CREATE INDEX profiles_region_created_idx ON profiles(data_region,created_at DESC);

CREATE TABLE profile_photos (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  profile_id uuid NOT NULL REFERENCES profiles(id),
  slot_type photo_slot_type NOT NULL,
  storage_path text NOT NULL,
  thumb_path text,
  card_path text,
  full_path text,
  moderation_status photo_moderation_status NOT NULL DEFAULT 'pending',
  moderation_reason text,
  moderated_by uuid,
  moderated_at timestamptz,
  approved_at timestamptz,
  expires_at timestamptz,
  face_match_score numeric(5,2) CHECK (face_match_score BETWEEN 0 AND 100),
  ai_quality_passed boolean,
  ai_quality_flags text[] NOT NULL DEFAULT '{}',
  is_primary boolean NOT NULL DEFAULT false,
  display_order smallint NOT NULL DEFAULT 0,
  deleted_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  CHECK (slot_type = 'close_up' OR face_match_score IS NULL),
  CHECK (slot_type = 'general' OR expires_at IS NULL OR expires_at = approved_at + interval '183 days')
);
CREATE UNIQUE INDEX profile_photos_one_primary_uq ON profile_photos(profile_id) WHERE is_primary AND deleted_at IS NULL;
CREATE INDEX profile_photos_profile_status_idx ON profile_photos(profile_id,moderation_status) WHERE deleted_at IS NULL;
CREATE INDEX profile_photos_expiry_idx ON profile_photos(expires_at) WHERE expires_at IS NOT NULL AND deleted_at IS NULL;

CREATE TABLE user_devices (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  profile_id uuid NOT NULL REFERENCES profiles(id),
  fcm_token text NOT NULL,
  platform text NOT NULL CHECK (platform IN ('ios','android')),
  device_name text,
  app_version text,
  is_active boolean NOT NULL DEFAULT true,
  last_used_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE(profile_id,fcm_token)
);
CREATE INDEX user_devices_active_idx ON user_devices(profile_id,is_active);
ALTER TABLE user_sessions ADD CONSTRAINT user_sessions_device_fk FOREIGN KEY (device_id) REFERENCES user_devices(id);

CREATE TABLE password_reset_attempts (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  identifier_hash varchar(128) NOT NULL,
  identifier_type text NOT NULL CHECK (identifier_type IN ('phone','email')),
  attempt_type text NOT NULL CHECK (attempt_type IN ('password_reset','otp_request','otp_verify')),
  ip_address_masked text,
  succeeded boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX password_reset_attempts_rate_idx ON password_reset_attempts(identifier_hash,created_at DESC);

CREATE TABLE duplicate_account_flags (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  profile_id_a uuid NOT NULL,
  profile_id_b uuid,
  detection_stage text NOT NULL CHECK (detection_stage IN ('registration','post_kyc','admin_manual')),
  signal_type text[] NOT NULL,
  confidence_score numeric(5,2) CHECK (confidence_score BETWEEN 0 AND 100),
  status text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','confirmed_duplicate','false_positive','merged')),
  action_taken text,
  reviewed_by uuid,
  reviewed_at timestamptz,
  notes text,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX duplicate_flags_queue_idx ON duplicate_account_flags(status,created_at) WHERE status='pending';

CREATE TABLE profile_videos (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  profile_id uuid NOT NULL REFERENCES profiles(id),
  storage_path text NOT NULL,
  duration_seconds smallint CHECK (duration_seconds BETWEEN 1 AND 60),
  moderation_status photo_moderation_status NOT NULL DEFAULT 'pending',
  moderated_by uuid,
  approved_at timestamptz,
  deleted_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE voice_introductions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  profile_id uuid NOT NULL REFERENCES profiles(id),
  storage_path text NOT NULL,
  duration_seconds smallint CHECK (duration_seconds BETWEEN 30 AND 60),
  moderation_status photo_moderation_status NOT NULL DEFAULT 'pending',
  approved_at timestamptz,
  deleted_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);

-- Profile subdomains
CREATE TABLE profile_background (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  religion text, community text, sub_community text, caste text, mother_tongue text, caste_visibility text,
  religion_details jsonb NOT NULL DEFAULT '{}',  -- FIX-17: sect, madhhab, prayer, hijab, manglik, rasi, nakshatra, gothram (validated in the service layer)
  ethnicity text, cultural_background text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE profile_personal (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  marital_status marital_status_type, height_cm smallint CHECK (height_cm BETWEEN 100 AND 250),
  diet text, smoking text, drinking text, physical_status text, about_me text,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE profile_education_career (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  education_level text, education_detail text, institution text, employment_status text, occupation text,
  employer text, annual_income numeric(14,2), income_currency char(3) DEFAULT 'INR',
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE profile_family (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  family_type text, family_values text, family_status text, father_occupation text, mother_occupation text,
  siblings_count smallint, siblings_married_count smallint, family_country varchar(2), family_city text,
  about_family text, metadata jsonb NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE profile_location (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  country_of_residence varchar(2), state text, city text, is_nri boolean NOT NULL DEFAULT false,
  years_abroad numeric(4,1), visa_status text, open_to_relocation boolean, preferred_countries text[] NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE partner_preferences (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  age_min smallint, age_max smallint, height_min_cm smallint, height_max_cm smallint,
  genders gender_type[] NOT NULL DEFAULT '{}', religions text[] NOT NULL DEFAULT '{}',
  communities text[] NOT NULL DEFAULT '{}', marital_statuses marital_status_type[] NOT NULL DEFAULT '{}',
  education_levels text[] NOT NULL DEFAULT '{}', income_min numeric(14,2), income_currency char(3) DEFAULT 'INR',
  countries text[] NOT NULL DEFAULT '{}', diets text[] NOT NULL DEFAULT '{}', smoking_preferences text[] NOT NULL DEFAULT '{}',
  drinking_preferences text[] NOT NULL DEFAULT '{}', open_to_nri boolean, hard_preference_fields text[] NOT NULL DEFAULT '{}',
  partner_description text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  CHECK (age_min IS NULL OR age_max IS NULL OR age_min <= age_max),
  CHECK (height_min_cm IS NULL OR height_max_cm IS NULL OR height_min_cm <= height_max_cm)
);
-- FIX-11: a misspelt name here would silently disable a hard preference, so the set is closed.
ALTER TABLE partner_preferences ADD CONSTRAINT partner_hard_fields_ck CHECK (hard_preference_fields <@ ARRAY['age','height','religions','communities','marital_statuses','education_levels','income','countries','diets','smoking','drinking','open_to_nri']::text[]);
CREATE TABLE profile_bios (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  bio text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE profile_field_change_requests (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  field_name text NOT NULL, old_value text, new_value text NOT NULL, reason text NOT NULL,
  requires_kyc_reverification boolean NOT NULL DEFAULT false,
  status text NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','approved','rejected','cancelled')),
  reviewed_by uuid, reviewed_at timestamptz, rejection_reason text, applied_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now()
);

-- Trust, safety, verification, moderation
CREATE TABLE kyc_verifications (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  id_type kyc_id_type NOT NULL, status kyc_status_type NOT NULL DEFAULT 'not_started',
  provider text, provider_reference text, document_object_key text, encrypted_result_object_key text,
  face_match_score numeric(5,2) CHECK(face_match_score BETWEEN 0 AND 100),
  face_matched boolean, name_match boolean, dob_match boolean,
  submitted_at timestamptz, reviewed_at timestamptz, reviewed_by uuid, rejection_reason text,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX kyc_profile_status_idx ON kyc_verifications(profile_id,status,created_at DESC);
CREATE TABLE photo_expiry_tracking (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_photo_id uuid NOT NULL UNIQUE REFERENCES profile_photos(id),
  profile_id uuid NOT NULL REFERENCES profiles(id), slot_type photo_slot_type NOT NULL,
  expires_at timestamptz NOT NULL, reminder_30d_sent_at timestamptz, reminder_14d_sent_at timestamptz, reminder_7d_sent_at timestamptz, reminder_1d_sent_at timestamptz,  -- FIX-5
  expired_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX photo_expiry_due_idx ON photo_expiry_tracking(expires_at) WHERE expired_at IS NULL;
CREATE TABLE content_moderation_queue (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid REFERENCES profiles(id),
  content_type text NOT NULL, content_id uuid NOT NULL, moderation_status photo_moderation_status NOT NULL DEFAULT 'pending',
  priority smallint NOT NULL DEFAULT 0, reason text, assigned_to uuid, reviewed_by uuid, reviewed_at timestamptz,
  decision_notes text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX moderation_queue_idx ON content_moderation_queue(moderation_status,priority DESC,created_at);
CREATE TABLE cache_invalidation_events (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid, event_type text NOT NULL,
  payload jsonb NOT NULL DEFAULT '{}', created_at timestamptz NOT NULL DEFAULT now(),
  processed_at timestamptz, attempts smallint NOT NULL DEFAULT 0, last_error text
);
CREATE INDEX cache_invalidation_pending_idx ON cache_invalidation_events(created_at) WHERE processed_at IS NULL;
CREATE TABLE user_blocks (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), blocker_profile_id uuid NOT NULL REFERENCES profiles(id),
  blocked_profile_id uuid NOT NULL REFERENCES profiles(id),
  created_at timestamptz NOT NULL DEFAULT now(), unblocked_at timestamptz,
  CHECK(blocker_profile_id <> blocked_profile_id)
);
CREATE UNIQUE INDEX user_blocks_active_pair_uq ON user_blocks(blocker_profile_id,blocked_profile_id) WHERE unblocked_at IS NULL;
CREATE TABLE user_reports (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), reporter_profile_id uuid NOT NULL REFERENCES profiles(id),
  reported_profile_id uuid NOT NULL REFERENCES profiles(id),
  reason report_reason NOT NULL, details text, status text NOT NULL DEFAULT 'open' CHECK(status IN ('open','reviewing','actioned','dismissed')),
  reference_no bigint GENERATED ALWAYS AS IDENTITY UNIQUE, source_thread_id uuid, evidence jsonb NOT NULL DEFAULT '[]', evidence_retain_until timestamptz,  -- FIX-16
  assigned_to uuid, resolved_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
  CHECK(reporter_profile_id <> reported_profile_id)
);

-- Matching and discovery
CREATE TABLE interests (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), sender_profile_id uuid NOT NULL REFERENCES profiles(id),
  receiver_profile_id uuid NOT NULL REFERENCES profiles(id),
  status interest_status_type NOT NULL DEFAULT 'pending', message text, expires_at timestamptz NOT NULL DEFAULT (now()+interval '30 days'),
  viewed_at timestamptz,  -- FIX-4
  responded_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  CHECK(sender_profile_id <> receiver_profile_id)
);
CREATE UNIQUE INDEX interests_one_open_pair_uq
  ON interests(sender_profile_id,receiver_profile_id) WHERE status IN ('pending','accepted');
CREATE INDEX interests_receiver_status_idx ON interests(receiver_profile_id,status,created_at DESC);
CREATE TABLE matches (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id_1 uuid NOT NULL REFERENCES profiles(id),
  profile_id_2 uuid NOT NULL REFERENCES profiles(id),
  status match_status_type NOT NULL DEFAULT 'active', matched_at timestamptz NOT NULL DEFAULT now(),
  closed_at timestamptz, closed_by_profile_id uuid REFERENCES profiles(id),
  CHECK(profile_id_1 < profile_id_2), UNIQUE(profile_id_1,profile_id_2)
);
CREATE TABLE match_closure_log (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), match_id uuid NOT NULL REFERENCES matches(id),
  profile_id_1 uuid NOT NULL, profile_id_2 uuid NOT NULL, closed_by_profile_id uuid,
  reason text, chat_access_revoked boolean NOT NULL DEFAULT false, chat_retained_internally boolean NOT NULL DEFAULT true,
  notification_sent_to_other_party boolean NOT NULL DEFAULT false, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE compatibility_score_cache (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  candidate_profile_id uuid NOT NULL REFERENCES profiles(id),
  score numeric(5,2) NOT NULL CHECK(score BETWEEN 0 AND 100), score_details jsonb NOT NULL DEFAULT '{}',
  calculated_at timestamptz NOT NULL DEFAULT now(), expires_at timestamptz,
  UNIQUE(profile_id,candidate_profile_id), CHECK(profile_id <> candidate_profile_id)
);
CREATE TABLE shortlists (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  shortlisted_profile_id uuid NOT NULL REFERENCES profiles(id),
  created_at timestamptz NOT NULL DEFAULT now(), UNIQUE(profile_id,shortlisted_profile_id),
  CHECK(profile_id <> shortlisted_profile_id)
);
CREATE TABLE profile_views (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), viewer_profile_id uuid NOT NULL REFERENCES profiles(id),
  viewed_profile_id uuid NOT NULL REFERENCES profiles(id), viewed_at timestamptz NOT NULL DEFAULT now(),
  CHECK(viewer_profile_id <> viewed_profile_id)
);
CREATE INDEX profile_views_target_time_idx ON profile_views(viewed_profile_id,viewed_at DESC);

-- Communication
CREATE TABLE chat_threads (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), match_id uuid NOT NULL UNIQUE REFERENCES matches(id),
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(), archived_at timestamptz
);
CREATE TABLE chat_messages (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), thread_id uuid NOT NULL REFERENCES chat_threads(id),
  sender_profile_id uuid REFERENCES profiles(id),  -- FIX-2: NULL allowed for system messages
  message_kind message_type NOT NULL, body text, media_object_key text, metadata jsonb NOT NULL DEFAULT '{}',
  sent_at timestamptz NOT NULL DEFAULT now(), edited_at timestamptz, deleted_at timestamptz,
  CHECK (body IS NOT NULL OR media_object_key IS NOT NULL OR message_kind IN ('system','call_event','meeting_card')),
  CHECK (sender_profile_id IS NOT NULL OR message_kind = 'system')  -- FIX-2
);
CREATE INDEX chat_messages_thread_time_idx ON chat_messages(thread_id,sent_at DESC);
ALTER TABLE user_reports ADD CONSTRAINT user_reports_source_thread_fk FOREIGN KEY (source_thread_id) REFERENCES chat_threads(id);
CREATE TABLE call_logs (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), match_id uuid NOT NULL REFERENCES matches(id),
  initiated_by_profile_id uuid NOT NULL REFERENCES profiles(id),
  call_kind call_type NOT NULL, status call_status NOT NULL DEFAULT 'initiated',
  agora_channel text, started_at timestamptz, ended_at timestamptz, duration_seconds integer,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE whatsapp_sessions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid REFERENCES profiles(id),  -- FIX-3: NULL until the WhatsApp user has a profile
  provider_session_id text, last_inbound_message_id text, phone_e164 varchar(16) NOT NULL, state text NOT NULL DEFAULT 'active',
  context jsonb NOT NULL DEFAULT '{}', expires_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX whatsapp_sessions_profile_idx ON whatsapp_sessions(profile_id,state);
CREATE UNIQUE INDEX whatsapp_sessions_one_active_uq ON whatsapp_sessions(phone_e164) WHERE state = 'active';  -- FIX-3
CREATE TABLE meeting_schedules (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), match_id uuid NOT NULL REFERENCES matches(id),
  proposed_by_profile_id uuid NOT NULL REFERENCES profiles(id),
  mode meeting_mode NOT NULL, status meeting_status NOT NULL DEFAULT 'proposed',
  scheduled_at timestamptz, timezone text, location_text text, meeting_url text,
  notes text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);

-- Family access and Wali controls
CREATE TABLE family_access_grants (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  granted_to_user_id uuid NOT NULL REFERENCES users(id),
  role family_role NOT NULL, can_send_interest boolean NOT NULL DEFAULT false,
  can_view_chat boolean NOT NULL DEFAULT false, can_manage_profile boolean NOT NULL DEFAULT false,
  granted_at timestamptz NOT NULL DEFAULT now(), revoked_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX family_grants_active_role_uq ON family_access_grants(profile_id,granted_to_user_id,role) WHERE revoked_at IS NULL;
CREATE INDEX family_grants_active_idx ON family_access_grants(profile_id,granted_to_user_id) WHERE revoked_at IS NULL;
CREATE TABLE wali_assignments (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  wali_user_id uuid NOT NULL REFERENCES users(id),
  must_co_approve_matches boolean NOT NULL DEFAULT false, assigned_at timestamptz NOT NULL DEFAULT now(),
  revoked_at timestamptz, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX wali_assignments_active_uq ON wali_assignments(profile_id,wali_user_id) WHERE revoked_at IS NULL;

-- Monetisation and payments
CREATE TABLE subscription_plans (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tier subscription_tier NOT NULL UNIQUE,
  display_name text NOT NULL, price numeric(12,2) NOT NULL DEFAULT 0 CHECK(price>=0), currency char(3) NOT NULL DEFAULT 'INR',
  billing_period text NOT NULL DEFAULT 'monthly', provider_plan_id text, features jsonb NOT NULL DEFAULT '{}',  -- FIX-14
  interests_limit_monthly integer, is_active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX subscription_plans_provider_plan_uq ON subscription_plans(provider_plan_id) WHERE provider_plan_id IS NOT NULL;
CREATE TABLE subscriptions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  plan_id uuid REFERENCES subscription_plans(id), tier subscription_tier NOT NULL,
  status subscription_status NOT NULL DEFAULT 'active', starts_at timestamptz NOT NULL DEFAULT now(),
  ends_at timestamptz, razorpay_subscription_id text, granted_by_admin_id uuid,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX subscriptions_profile_status_idx ON subscriptions(profile_id,status,ends_at DESC);
CREATE UNIQUE INDEX subscriptions_one_live_uq ON subscriptions(profile_id) WHERE status IN ('active','past_due');  -- FIX-7
CREATE TABLE payment_transactions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  payment_kind payment_type NOT NULL, status payment_status NOT NULL DEFAULT 'initiated',
  amount numeric(14,2) NOT NULL CHECK(amount>=0), currency char(3) NOT NULL DEFAULT 'INR',
  provider text NOT NULL DEFAULT 'razorpay', provider_order_id text, razorpay_payment_id text,
  provider_signature_verified boolean NOT NULL DEFAULT false, idempotency_key text NOT NULL UNIQUE,  -- FIX-8
  metadata jsonb NOT NULL DEFAULT '{}', paid_at timestamptz, refunded_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX payment_provider_order_uq ON payment_transactions(provider,provider_order_id) WHERE provider_order_id IS NOT NULL;  -- FIX-8
CREATE UNIQUE INDEX payment_provider_payment_uq ON payment_transactions(provider,razorpay_payment_id) WHERE razorpay_payment_id IS NOT NULL;
CREATE INDEX payment_pending_poll_idx ON payment_transactions(created_at) WHERE status IN ('initiated','pending');
CREATE TABLE interest_usage_tracking (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  usage_month date NOT NULL, interests_sent integer NOT NULL DEFAULT 0 CHECK(interests_sent>=0),
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE(profile_id,usage_month)
);
CREATE TABLE subscription_grace_periods (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), subscription_id uuid NOT NULL REFERENCES subscriptions(id),
  profile_id uuid NOT NULL REFERENCES profiles(id),
  failed_payment_transaction_id uuid REFERENCES payment_transactions(id),
  starts_at timestamptz NOT NULL, ends_at timestamptz NOT NULL, resolved_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), CHECK(ends_at>starts_at)
);
CREATE TABLE detective_requests (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), subject_profile_id uuid NOT NULL REFERENCES profiles(id),
  requested_by_profile_id uuid NOT NULL REFERENCES profiles(id),
  check_type detective_check_type NOT NULL, status detective_request_status NOT NULL DEFAULT 'payment_pending',
  payment_transaction_id uuid REFERENCES payment_transactions(id),
  provider_reference text, submitted_at timestamptz, completed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE detective_reports (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), detective_request_id uuid NOT NULL UNIQUE REFERENCES detective_requests(id),
  encrypted_report_object_key text NOT NULL, kms_key_id text NOT NULL, wrapped_data_key bytea NOT NULL,  -- FIX-15: per-report envelope key (destroy = crypto-shred)
  content_hash text NOT NULL,
  report_metadata jsonb NOT NULL DEFAULT '{}', released_at timestamptz,
  expires_at timestamptz NOT NULL DEFAULT (now() + interval '365 days'), deleted_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now()
);

-- FIX-9: provider webhook de-duplication (Razorpay, HyperVerge, Meta, Agora). Insert first; skip processing on unique violation.
-- payload can contain personal data: purge processed rows on a short retention window.
CREATE TABLE webhook_events (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), provider text NOT NULL, event_id text NOT NULL, event_type text,
  payload jsonb NOT NULL DEFAULT '{}', received_at timestamptz NOT NULL DEFAULT now(),
  processed_at timestamptz, attempts smallint NOT NULL DEFAULT 0, last_error text,
  UNIQUE(provider,event_id)
);
CREATE INDEX webhook_events_unprocessed_idx ON webhook_events(received_at) WHERE processed_at IS NULL;
-- FIX-9: standard ShedLock (JDBC provider) table so scheduled jobs run once across multiple Spring Boot instances.
CREATE TABLE shedlock (
  name varchar(64) PRIMARY KEY, lock_until timestamp(3) NOT NULL, locked_at timestamp(3) NOT NULL, locked_by varchar(255) NOT NULL
);

-- Notifications
CREATE TABLE notifications (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  channel text NOT NULL CHECK(channel IN ('push','email','sms','whatsapp','in_app')),
  title text, body text, payload jsonb NOT NULL DEFAULT '{}', read_at timestamptz,
  delivery_status text NOT NULL DEFAULT 'queued' CHECK(delivery_status IN ('queued','sent','delivered','failed')),
  sent_at timestamptz, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX notifications_inbox_idx ON notifications(profile_id,created_at DESC);
CREATE TABLE notification_preferences (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id),
  push_enabled boolean NOT NULL DEFAULT true, email_enabled boolean NOT NULL DEFAULT true,
  sms_enabled boolean NOT NULL DEFAULT true, whatsapp_enabled boolean NOT NULL DEFAULT false,
  in_app_enabled boolean NOT NULL DEFAULT true, quiet_hours jsonb NOT NULL DEFAULT '{}',
  updated_at timestamptz NOT NULL DEFAULT now()
);

-- Administration, audit, consent and compliance
CREATE TABLE admin_users (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), full_name text NOT NULL, email varchar(320) NOT NULL UNIQUE,
  password_hash text, is_active boolean NOT NULL DEFAULT true, mfa_required boolean NOT NULL DEFAULT true,
  last_login_at timestamptz, created_by uuid, created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE admin_role_assignments (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), admin_user_id uuid NOT NULL REFERENCES admin_users(id),
  role admin_role_type NOT NULL, granted_by uuid REFERENCES admin_users(id),
  granted_at timestamptz NOT NULL DEFAULT now(), revoked_at timestamptz, is_active boolean NOT NULL DEFAULT true
);
CREATE UNIQUE INDEX admin_role_active_uq ON admin_role_assignments(admin_user_id,role) WHERE is_active AND revoked_at IS NULL;
CREATE TABLE feature_flags (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), flag_key text NOT NULL UNIQUE, is_enabled boolean NOT NULL DEFAULT false,
  enabled_for_tiers subscription_tier[] NOT NULL DEFAULT '{}', enabled_for_regions data_region[] NOT NULL DEFAULT '{}',
  rollout_percentage smallint NOT NULL DEFAULT 0 CHECK(rollout_percentage BETWEEN 0 AND 100),
  description text, updated_by uuid REFERENCES admin_users(id),
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE audit_logs (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), actor_type text NOT NULL, actor_id uuid,
  action text NOT NULL, entity_type text NOT NULL, entity_id uuid,
  old_state jsonb, new_state jsonb, ip_address_masked text, request_id text,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX audit_logs_entity_idx ON audit_logs(entity_type,entity_id,created_at DESC);
CREATE INDEX audit_logs_actor_idx ON audit_logs(actor_type,actor_id,created_at DESC);
CREATE TABLE consent_records (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL,
  consent_type text NOT NULL, version text NOT NULL, action text NOT NULL CHECK(action IN ('given','withdrawn','re_given')),
  channel text NOT NULL, ip_address_masked text, user_agent text, withdrawal_reason text,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX consent_records_profile_time_idx ON consent_records(profile_id,created_at DESC);
CREATE TABLE data_erasure_requests (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL,
  email_at_request text, phone_at_request varchar(16),
  deletion_reason text NOT NULL CHECK (deletion_reason IN (
    'found_a_match','taking_a_break','privacy_concerns','poor_experience',
    'too_many_notifications','creating_another_account','other'
  )),
  deletion_reason_details text,
  status text NOT NULL DEFAULT 'requested' CHECK(status IN ('requested','verified','in_progress','completed','rejected')),
  request_channel text NOT NULL, sla_deadline timestamptz NOT NULL,
  profile_deleted_at timestamptz, pii_wiped_at timestamptz, media_deleted_at timestamptz,
  backup_expiry_due_at timestamptz, backup_expiry_confirmed_at timestamptz,
  retention_exception_reason text, retention_review_due_at timestamptz,
  completed_at timestamptz, handled_by uuid REFERENCES admin_users(id),
  notes text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT erasure_other_reason_details_ck CHECK (
    deletion_reason <> 'other' OR NULLIF(btrim(deletion_reason_details), '') IS NOT NULL
  ),
  CONSTRAINT erasure_backup_dates_ck CHECK (
    backup_expiry_confirmed_at IS NULL OR backup_expiry_due_at IS NOT NULL
  )
);
CREATE INDEX data_erasure_requests_profile_status_idx ON data_erasure_requests(profile_id,status,created_at DESC);
CREATE INDEX data_erasure_requests_pending_idx ON data_erasure_requests(sla_deadline) WHERE status IN ('requested','verified','in_progress');

-- Prevent identifier release unless a completed erasure request exists for the account.
CREATE OR REPLACE FUNCTION require_completed_erasure_before_identity_release()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE v_profile_id uuid;
BEGIN
  IF (OLD.phone_e164 IS DISTINCT FROM NEW.phone_e164 AND NEW.phone_e164 IS NULL)
     OR (OLD.email IS DISTINCT FROM NEW.email AND NEW.email IS NULL) THEN
    SELECT p.id INTO v_profile_id FROM profiles p WHERE p.user_id = OLD.id;
    IF v_profile_id IS NULL OR NOT EXISTS (
      SELECT 1 FROM data_erasure_requests r
      WHERE r.profile_id = v_profile_id
        AND r.status = 'completed'
        AND r.completed_at IS NOT NULL
        AND r.pii_wiped_at IS NOT NULL
        AND r.media_deleted_at IS NOT NULL
    ) THEN
      RAISE EXCEPTION 'Phone/email can only be released after an approved erasure is completed';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER users_identity_release_guard
BEFORE UPDATE OF phone_e164,email ON users
FOR EACH ROW EXECUTE FUNCTION require_completed_erasure_before_identity_release();

CREATE OR REPLACE FUNCTION require_completed_erasure_before_profile_identity_release()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (OLD.phone_number IS DISTINCT FROM NEW.phone_number AND NEW.phone_number IS NULL)
     OR (OLD.email IS DISTINCT FROM NEW.email AND NEW.email IS NULL) THEN
    IF NOT EXISTS (
      SELECT 1 FROM data_erasure_requests r
      WHERE r.profile_id = OLD.id
        AND r.status = 'completed'
        AND r.completed_at IS NOT NULL
        AND r.pii_wiped_at IS NOT NULL
        AND r.media_deleted_at IS NOT NULL
    ) THEN
      RAISE EXCEPTION 'Profile phone/email can only be released after an approved erasure is completed';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER profiles_identity_release_guard
BEFORE UPDATE OF phone_number,email ON profiles
FOR EACH ROW EXECUTE FUNCTION require_completed_erasure_before_profile_identity_release();
CREATE TABLE platform_appeals (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL,
  appeal_type text NOT NULL, original_decision_id uuid, original_decision_by uuid REFERENCES admin_users(id),
  user_explanation text NOT NULL, evidence_object_keys text[] NOT NULL DEFAULT '{}',
  status text NOT NULL DEFAULT 'submitted' CHECK(status IN ('submitted','assigned','under_review','upheld','overturned','closed')),
  assigned_to uuid REFERENCES admin_users(id), sla_deadline timestamptz,
  outcome_reason text, action_taken text, resolved_by uuid REFERENCES admin_users(id),
  resolved_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE platform_appeals
  ADD CONSTRAINT appeals_reviewer_not_original_ck CHECK (assigned_to IS NULL OR original_decision_by IS NULL OR assigned_to <> original_decision_by),
  ADD CONSTRAINT appeals_resolver_not_original_ck CHECK (resolved_by IS NULL OR original_decision_by IS NULL OR resolved_by <> original_decision_by);  -- FIX-10
CREATE TABLE success_stories (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id_1 uuid NOT NULL REFERENCES profiles(id),
  profile_id_2 uuid NOT NULL REFERENCES profiles(id),
  match_id uuid REFERENCES matches(id), story_text text NOT NULL,
  wedding_date date, wedding_photo_object_key text, is_approved boolean, is_featured boolean NOT NULL DEFAULT false,
  approved_by uuid REFERENCES admin_users(id),
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  CHECK(profile_id_1 <> profile_id_2)
);

-- Phase 3 marketplace: schema is provisioned now; APIs/UI can be delivered later.
CREATE TABLE vendors (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), business_name text NOT NULL, category vendor_category NOT NULL,
  contact_email varchar(320), contact_phone varchar(16), data_region data_region NOT NULL DEFAULT 'in',
  is_verified boolean NOT NULL DEFAULT false, is_active boolean NOT NULL DEFAULT false,
  commission_rate numeric(5,2) NOT NULL DEFAULT 0 CHECK(commission_rate BETWEEN 0 AND 100),
  metadata jsonb NOT NULL DEFAULT '{}', deleted_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX vendors_category_region_idx ON vendors(category,data_region) WHERE is_active AND deleted_at IS NULL;
CREATE TABLE vendor_services (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), vendor_id uuid NOT NULL REFERENCES vendors(id),
  name text NOT NULL, description text, price numeric(14,2) NOT NULL CHECK(price>=0),
  currency char(3) NOT NULL DEFAULT 'INR', availability jsonb NOT NULL DEFAULT '{}',
  is_active boolean NOT NULL DEFAULT true, metadata jsonb NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX vendor_services_vendor_idx ON vendor_services(vendor_id,is_active);
CREATE TABLE service_bookings (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), profile_id uuid NOT NULL REFERENCES profiles(id),
  vendor_service_id uuid NOT NULL REFERENCES vendor_services(id),
  status booking_status NOT NULL DEFAULT 'pending', event_date date, amount numeric(14,2) NOT NULL CHECK(amount>=0),
  currency char(3) NOT NULL DEFAULT 'INR', commission_amount numeric(14,2) NOT NULL DEFAULT 0 CHECK(commission_amount>=0),
  payment_transaction_id uuid REFERENCES payment_transactions(id),
  notes text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX service_bookings_profile_idx ON service_bookings(profile_id,created_at DESC);
CREATE TABLE vendor_reviews (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(), booking_id uuid NOT NULL UNIQUE REFERENCES service_bookings(id),
  vendor_id uuid NOT NULL REFERENCES vendors(id), profile_id uuid NOT NULL REFERENCES profiles(id),
  rating smallint NOT NULL CHECK(rating BETWEEN 1 AND 5), review_text text,
  moderation_status photo_moderation_status NOT NULL DEFAULT 'pending', vendor_response text,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);

-- FIX-18: reviewer/moderator columns now reference admin_users (single database; no longer a separate auth project).
ALTER TABLE profile_photos ADD CONSTRAINT profile_photos_moderated_by_fk FOREIGN KEY (moderated_by) REFERENCES admin_users(id);
ALTER TABLE profile_videos ADD CONSTRAINT profile_videos_moderated_by_fk FOREIGN KEY (moderated_by) REFERENCES admin_users(id);
ALTER TABLE kyc_verifications ADD CONSTRAINT kyc_reviewed_by_fk FOREIGN KEY (reviewed_by) REFERENCES admin_users(id);
ALTER TABLE duplicate_account_flags ADD CONSTRAINT dup_flags_reviewed_by_fk FOREIGN KEY (reviewed_by) REFERENCES admin_users(id);
ALTER TABLE content_moderation_queue ADD CONSTRAINT cmq_assigned_to_fk FOREIGN KEY (assigned_to) REFERENCES admin_users(id);
ALTER TABLE content_moderation_queue ADD CONSTRAINT cmq_reviewed_by_fk FOREIGN KEY (reviewed_by) REFERENCES admin_users(id);
ALTER TABLE user_reports ADD CONSTRAINT user_reports_assigned_to_fk FOREIGN KEY (assigned_to) REFERENCES admin_users(id);
ALTER TABLE profile_field_change_requests ADD CONSTRAINT pfcr_reviewed_by_fk FOREIGN KEY (reviewed_by) REFERENCES admin_users(id);
ALTER TABLE subscriptions ADD CONSTRAINT subscriptions_granted_by_fk FOREIGN KEY (granted_by_admin_id) REFERENCES admin_users(id);
ALTER TABLE admin_users ADD CONSTRAINT admin_users_created_by_fk FOREIGN KEY (created_by) REFERENCES admin_users(id);

-- FIX-19: hot-path indexes (PostgreSQL does not index foreign-key columns automatically) and slot integrity.
-- One approved and one pending photo per mandatory slot: a renewal can be pending while the old photo is still approved.
CREATE UNIQUE INDEX profile_photos_slot_approved_uq ON profile_photos(profile_id,slot_type) WHERE slot_type <> 'general' AND moderation_status = 'approved' AND deleted_at IS NULL;
CREATE UNIQUE INDEX profile_photos_slot_pending_uq ON profile_photos(profile_id,slot_type) WHERE slot_type <> 'general' AND moderation_status = 'pending' AND deleted_at IS NULL;
CREATE INDEX matches_profile2_status_idx ON matches(profile_id_2,status);
CREATE INDEX user_blocks_blocked_idx ON user_blocks(blocked_profile_id);
CREATE INDEX compat_score_feed_idx ON compatibility_score_cache(profile_id,score DESC);
CREATE INDEX interests_expiry_idx ON interests(expires_at) WHERE status = 'pending';
CREATE INDEX meeting_reminder_idx ON meeting_schedules(scheduled_at) WHERE status = 'confirmed';
CREATE INDEX notifications_unread_idx ON notifications(profile_id) WHERE read_at IS NULL;

-- Age validation belongs in a trigger (not a volatile CHECK constraint).
CREATE OR REPLACE FUNCTION enforce_adult_profile() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.date_of_birth IS NOT NULL AND NEW.date_of_birth > (CURRENT_DATE - INTERVAL '18 years')::date THEN
    RAISE EXCEPTION 'Hubby accounts require the profile owner to be at least 18 years old';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER profiles_adult_check BEFORE INSERT OR UPDATE OF date_of_birth ON profiles
FOR EACH ROW EXECUTE FUNCTION enforce_adult_profile();

-- Photo expiry clock: 183 days for close-up/full-body; general photos do not expire.
CREATE OR REPLACE FUNCTION sync_profile_photo_expiry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.moderation_status = 'approved' AND NEW.approved_at IS NULL THEN NEW.approved_at := now(); END IF;
  IF NEW.slot_type IN ('close_up','full_body') AND NEW.moderation_status = 'approved' THEN
    NEW.expires_at := NEW.approved_at + INTERVAL '183 days';
  ELSE
    NEW.expires_at := NULL;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER profile_photo_expiry_sync BEFORE INSERT OR UPDATE OF moderation_status,slot_type,approved_at ON profile_photos
FOR EACH ROW EXECUTE FUNCTION sync_profile_photo_expiry();

CREATE OR REPLACE FUNCTION sync_photo_expiry_tracking() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.slot_type IN ('close_up','full_body') AND NEW.moderation_status = 'approved'
     AND NEW.expires_at IS NOT NULL AND NEW.deleted_at IS NULL THEN
    INSERT INTO photo_expiry_tracking(profile_photo_id,profile_id,slot_type,expires_at)
    VALUES (NEW.id,NEW.profile_id,NEW.slot_type,NEW.expires_at)
    ON CONFLICT(profile_photo_id) DO UPDATE
      SET profile_id=EXCLUDED.profile_id,slot_type=EXCLUDED.slot_type,
          expires_at=EXCLUDED.expires_at,expired_at=NULL,updated_at=now();
  ELSE
    UPDATE photo_expiry_tracking SET expired_at=COALESCE(expired_at,now()),updated_at=now()
    WHERE profile_photo_id=NEW.id;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER profile_photo_expiry_tracking_sync
AFTER INSERT OR UPDATE OF moderation_status,slot_type,approved_at,deleted_at ON profile_photos
FOR EACH ROW EXECUTE FUNCTION sync_photo_expiry_tracking();

-- Audit and consent records are append-only.
CREATE OR REPLACE FUNCTION reject_immutable_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION '% is append-only; UPDATE/DELETE is prohibited', TG_TABLE_NAME; END $$;
CREATE TRIGGER audit_logs_immutable BEFORE UPDATE OR DELETE ON audit_logs
FOR EACH ROW EXECUTE FUNCTION reject_immutable_mutation();
CREATE TRIGGER consent_records_immutable BEFORE UPDATE OR DELETE ON consent_records
FOR EACH ROW EXECUTE FUNCTION reject_immutable_mutation();
-- FIX-12: row triggers do not fire on TRUNCATE.
CREATE TRIGGER audit_logs_no_truncate BEFORE TRUNCATE ON audit_logs
FOR EACH STATEMENT EXECUTE FUNCTION reject_immutable_mutation();
CREATE TRIGGER consent_records_no_truncate BEFORE TRUNCATE ON consent_records
FOR EACH STATEMENT EXECUTE FUNCTION reject_immutable_mutation();

-- Maintain updated_at on mutable tables.
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY[
    'users','pending_registrations','profiles','profile_photos','duplicate_account_flags',
    'profile_videos','voice_introductions','profile_background','profile_personal',
    'profile_education_career','profile_family','profile_location','partner_preferences',
    'profile_bios','kyc_verifications','photo_expiry_tracking','content_moderation_queue',
    'interests','chat_threads','whatsapp_sessions','meeting_schedules','subscription_plans',
    'subscriptions','payment_transactions','interest_usage_tracking','detective_requests',
    'admin_users','feature_flags','data_erasure_requests','platform_appeals','success_stories',
    'vendors','vendor_services','service_bookings','vendor_reviews','notification_preferences'  -- FIX-13
  ] LOOP
    EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE ON %I FOR EACH ROW EXECUTE FUNCTION set_updated_at()',t||'_set_updated_at',t);
  END LOOP;
END $$;


-- Soft-delete markers for mutable records; immutable audit/consent are append-only.
ALTER TABLE pending_registrations ADD COLUMN deleted_at timestamptz;
ALTER TABLE otp_verifications ADD COLUMN deleted_at timestamptz;
ALTER TABLE user_sessions ADD COLUMN deleted_at timestamptz;
ALTER TABLE user_devices ADD COLUMN deleted_at timestamptz;
ALTER TABLE password_reset_attempts ADD COLUMN deleted_at timestamptz;
ALTER TABLE duplicate_account_flags ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_background ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_personal ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_education_career ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_family ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_location ADD COLUMN deleted_at timestamptz;
ALTER TABLE partner_preferences ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_bios ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_field_change_requests ADD COLUMN deleted_at timestamptz;
ALTER TABLE kyc_verifications ADD COLUMN deleted_at timestamptz;
ALTER TABLE photo_expiry_tracking ADD COLUMN deleted_at timestamptz;
ALTER TABLE content_moderation_queue ADD COLUMN deleted_at timestamptz;
ALTER TABLE cache_invalidation_events ADD COLUMN deleted_at timestamptz;
ALTER TABLE user_blocks ADD COLUMN deleted_at timestamptz;
ALTER TABLE user_reports ADD COLUMN deleted_at timestamptz;
ALTER TABLE interests ADD COLUMN deleted_at timestamptz;
ALTER TABLE matches ADD COLUMN deleted_at timestamptz;
ALTER TABLE match_closure_log ADD COLUMN deleted_at timestamptz;
ALTER TABLE compatibility_score_cache ADD COLUMN deleted_at timestamptz;
ALTER TABLE shortlists ADD COLUMN deleted_at timestamptz;
ALTER TABLE profile_views ADD COLUMN deleted_at timestamptz;
ALTER TABLE chat_threads ADD COLUMN deleted_at timestamptz;
-- chat_messages.deleted_at is declared in CREATE TABLE; no ALTER needed.
ALTER TABLE call_logs ADD COLUMN deleted_at timestamptz;
ALTER TABLE whatsapp_sessions ADD COLUMN deleted_at timestamptz;
ALTER TABLE meeting_schedules ADD COLUMN deleted_at timestamptz;
ALTER TABLE family_access_grants ADD COLUMN deleted_at timestamptz;
ALTER TABLE wali_assignments ADD COLUMN deleted_at timestamptz;
ALTER TABLE subscription_plans ADD COLUMN deleted_at timestamptz;
ALTER TABLE subscriptions ADD COLUMN deleted_at timestamptz;
ALTER TABLE payment_transactions ADD COLUMN deleted_at timestamptz;
ALTER TABLE interest_usage_tracking ADD COLUMN deleted_at timestamptz;
ALTER TABLE subscription_grace_periods ADD COLUMN deleted_at timestamptz;
ALTER TABLE detective_requests ADD COLUMN deleted_at timestamptz;
ALTER TABLE notifications ADD COLUMN deleted_at timestamptz;
ALTER TABLE notification_preferences ADD COLUMN deleted_at timestamptz;
ALTER TABLE admin_role_assignments ADD COLUMN deleted_at timestamptz;
ALTER TABLE feature_flags ADD COLUMN deleted_at timestamptz;
ALTER TABLE webhook_events ADD COLUMN deleted_at timestamptz;
ALTER TABLE vendor_services ADD COLUMN deleted_at timestamptz;
ALTER TABLE service_bookings ADD COLUMN deleted_at timestamptz;
ALTER TABLE vendor_reviews ADD COLUMN deleted_at timestamptz;

-- A profile may replace a soft-deleted introduction, but may have only one live asset of each type.
CREATE UNIQUE INDEX profile_videos_one_live_uq ON profile_videos(profile_id) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX voice_introductions_one_live_uq ON voice_introductions(profile_id) WHERE deleted_at IS NULL;


-- Rebuild live-row indexes after all relevant soft-delete columns exist.
DROP INDEX user_blocks_active_pair_uq;
CREATE UNIQUE INDEX user_blocks_active_pair_uq ON user_blocks(blocker_profile_id,blocked_profile_id) WHERE unblocked_at IS NULL AND deleted_at IS NULL;
DROP INDEX interests_one_open_pair_uq;
CREATE UNIQUE INDEX interests_one_open_pair_uq ON interests(sender_profile_id,receiver_profile_id) WHERE status IN ('pending','accepted') AND deleted_at IS NULL;
DROP INDEX family_grants_active_role_uq;
CREATE UNIQUE INDEX family_grants_active_role_uq ON family_access_grants(profile_id,granted_to_user_id,role) WHERE revoked_at IS NULL AND deleted_at IS NULL;
DROP INDEX family_grants_active_idx;
CREATE INDEX family_grants_active_idx ON family_access_grants(profile_id,granted_to_user_id) WHERE revoked_at IS NULL AND deleted_at IS NULL;
DROP INDEX wali_assignments_active_uq;
CREATE UNIQUE INDEX wali_assignments_active_uq ON wali_assignments(profile_id,wali_user_id) WHERE revoked_at IS NULL AND deleted_at IS NULL;
DROP INDEX subscriptions_one_live_uq;
CREATE UNIQUE INDEX subscriptions_one_live_uq ON subscriptions(profile_id) WHERE status IN ('active','past_due') AND deleted_at IS NULL;
DROP INDEX admin_role_active_uq;
CREATE UNIQUE INDEX admin_role_active_uq ON admin_role_assignments(admin_user_id,role) WHERE is_active AND revoked_at IS NULL AND deleted_at IS NULL;
CREATE INDEX user_sessions_user_active_not_deleted_idx ON user_sessions(user_id,expires_at) WHERE revoked_at IS NULL AND deleted_at IS NULL;

-- Hubby policy: physical DELETE and TRUNCATE are prohibited on application data.
CREATE OR REPLACE FUNCTION prevent_hard_delete() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Hard deletes are disabled. Use the approved soft-delete/anonymization workflow.'; END $$;
CREATE OR REPLACE FUNCTION prevent_truncate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'TRUNCATE is disabled. Use the approved soft-delete/anonymization workflow.'; END $$;
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY[
    'users','pending_registrations','otp_verifications','user_sessions','profiles','profile_photos',
    'user_devices','password_reset_attempts','duplicate_account_flags','profile_videos','voice_introductions',
    'profile_background','profile_personal','profile_education_career','profile_family','profile_location',
    'partner_preferences','profile_bios','profile_field_change_requests','kyc_verifications',
    'photo_expiry_tracking','content_moderation_queue','cache_invalidation_events','user_blocks','user_reports',
    'interests','matches','match_closure_log','compatibility_score_cache','shortlists','profile_views',
    'chat_threads','chat_messages','call_logs','whatsapp_sessions','meeting_schedules','family_access_grants',
    'wali_assignments','subscription_plans','subscriptions','payment_transactions','interest_usage_tracking',
    'subscription_grace_periods','detective_requests','detective_reports','webhook_events','notifications',
    'notification_preferences','admin_users','admin_role_assignments','feature_flags',
    'data_erasure_requests','platform_appeals','success_stories','vendors','vendor_services',
    'service_bookings','vendor_reviews'
  ] LOOP
    EXECUTE format('CREATE TRIGGER %I BEFORE DELETE ON %I FOR EACH ROW EXECUTE FUNCTION prevent_hard_delete()',t||'_no_hard_delete',t);
    EXECUTE format('CREATE TRIGGER %I BEFORE TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION prevent_truncate()',t||'_no_truncate',t);
  END LOOP;
END $$;


CREATE INDEX pending_reg_expiry_idx ON pending_registrations(expires_at) WHERE completed_at IS NULL;
CREATE INDEX otp_soft_cleanup_idx ON otp_verifications(expires_at) WHERE consumed_at IS NULL AND deleted_at IS NULL;
CREATE INDEX webhook_events_retention_idx ON webhook_events(processed_at) WHERE processed_at IS NOT NULL AND deleted_at IS NULL;

-- Additional soft-delete markers for mutable administrative/compliance records.
ALTER TABLE admin_users ADD COLUMN deleted_at timestamptz;
ALTER TABLE data_erasure_requests ADD COLUMN deleted_at timestamptz;
ALTER TABLE platform_appeals ADD COLUMN deleted_at timestamptz;
ALTER TABLE success_stories ADD COLUMN deleted_at timestamptz;

-- Seed the documented free tier. Prices/paid entitlements are deliberately not invented.
INSERT INTO subscription_plans(tier,display_name,price,currency,billing_period,is_active)
VALUES ('free','Free',0,'INR','monthly',true)
ON CONFLICT(tier) DO NOTHING;

COMMENT ON TABLE users IS 'Authentication identity. Phone/email remain reserved through soft deletion and are released only when the approved erasure workflow clears them. Password hashes only.';
COMMENT ON TABLE data_erasure_requests IS 'Account deletion and erasure workflow. Require a reason; release identity fields only after approved erasure completes. Backup expiry and lawful retention are tracked separately.';
COMMENT ON TABLE pending_registrations IS 'Registration staging: Firebase verifies phone OTP; backend verifies email OTP when supplied.';
COMMENT ON TABLE profiles IS 'Matrimony profile linked one-to-one to users; private identity fields are never exposed in discovery.';
COMMENT ON COLUMN profile_photos.storage_path IS 'Private S3 object key, not a public URL.';
COMMENT ON TABLE audit_logs IS 'Append-only security and business audit trail; redact or mask PII before insert.';
COMMENT ON TABLE consent_records IS 'Append-only consent history. A withdrawal creates a new row; never edit prior consent.';
COMMENT ON TABLE vendors IS 'Phase 3 marketplace foundation. No marketplace API is implied by this schema.';
