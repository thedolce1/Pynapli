-- SEC-7 (#14): the account-farm ledger stores a keyed device code, not a bare hash.
--
-- account_device_links.device_hash was an unsalted SHA-256 of the client's device id, which anyone holding
-- the raw id (a predictable value) could recompute and link, and rows were kept forever. From now on the
-- server writes HMAC-SHA256(K2, "device-ledger:" + device id) (ContactBlockTokens.deviceLedgerKey) and
-- DataRetentionService deletes rows 12 months after they were written (the RT-5 D4 deletion-fingerprint
-- window), a deleted account's included.
--
-- The existing bare-hash rows can't be converted (the raw id was never stored) and would never match a
-- keyed row, so they are deleted (pre-launch: test accounts only). Farm detection only looks back 24
-- hours; the shared-device checks that join this table rebuild as accounts sign up, and the partner-link
-- check also reads user_sessions.device_id.
DELETE FROM account_device_links;

CREATE INDEX IF NOT EXISTS idx_account_device_links_created
ON account_device_links (created_at);
