-- 1. Password is collected only after verification.
ALTER TABLE pending_registrations
ALTER COLUMN password_hash DROP NOT NULL;


-- 2. Allow deleted pending registrations to release
-- their phone numbers for future registrations.
DROP INDEX IF EXISTS pending_reg_phone_active_uq;

CREATE UNIQUE INDEX pending_reg_phone_active_uq
ON pending_registrations(phone_e164)
WHERE completed_at IS NULL
  AND deleted_at IS NULL;


-- 3. Allow deleted pending registrations to release
-- their email addresses.
DROP INDEX IF EXISTS pending_reg_email_active_uq;

CREATE UNIQUE INDEX pending_reg_email_active_uq
ON pending_registrations(email)
WHERE email IS NOT NULL
  AND completed_at IS NULL
  AND deleted_at IS NULL;


-- 4. Ensure a registration cannot be completed
-- without all required verification and a password.
ALTER TABLE pending_registrations
ADD CONSTRAINT pending_reg_completion_requirements_ck
CHECK (
    completed_at IS NULL
    OR (
        password_hash IS NOT NULL
        AND phone_verified_at IS NOT NULL
        AND (
            email IS NULL
            OR email_verified_at IS NOT NULL
        )
    )
);