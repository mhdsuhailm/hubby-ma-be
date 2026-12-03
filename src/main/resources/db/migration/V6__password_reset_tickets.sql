ALTER TABLE otp_verifications
  ADD COLUMN verified_at timestamptz,
  ADD COLUMN reset_ticket_hash varchar(64);

CREATE UNIQUE INDEX otp_reset_ticket_hash_uq
  ON otp_verifications(reset_ticket_hash)
  WHERE reset_ticket_hash IS NOT NULL;
