-- SEC-3 finding 53: a data-export archive must not outlive account deletion. The deletion
-- transaction expires the member's export requests and nulls their download links; the archive
-- objects are deleted after the commit, and this column records each delete so a failed one is
-- retried by the export worker until it succeeds.
ALTER TABLE account_data_export_requests
    ADD COLUMN IF NOT EXISTS archive_deleted_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_account_data_export_requests_archive_pending
ON account_data_export_requests(user_id)
WHERE archive_deleted_at IS NULL
  AND status = 'expired';
