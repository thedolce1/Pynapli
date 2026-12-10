-- SEC-1 review: every forgot-password request gets its own code row, bound to the opaque handle the
-- request answered with (resetRequestId). Only a hash of the handle is stored. A code is checked by
-- handle, so guesses made on someone else's handle (or with none) can never spend the owner's code,
-- and a new request no longer retires the codes before it. Rows written before this migration have no
-- handle and can't be checked any more; they expire within 30 minutes.
ALTER TABLE password_reset_codes ADD COLUMN IF NOT EXISTS request_hash TEXT;

CREATE UNIQUE INDEX IF NOT EXISTS idx_password_reset_codes_request_hash
    ON password_reset_codes (request_hash)
    WHERE request_hash IS NOT NULL;
