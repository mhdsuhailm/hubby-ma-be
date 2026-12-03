-- An e-mail address is only proven to belong to someone once its OTP has been verified.
-- Letting an unverified pending registration reserve an address allowed anyone with a verified phone number to
-- block (and probe) another person's e-mail for the whole pending window. Uniqueness is enforced where it matters:
-- on users.email (users_email_reserved_uq) when the registration is completed.
DROP INDEX IF EXISTS pending_reg_email_active_uq;

CREATE INDEX IF NOT EXISTS pending_reg_email_active_idx
ON pending_registrations(email)
WHERE email IS NOT NULL
  AND completed_at IS NULL
  AND deleted_at IS NULL;
