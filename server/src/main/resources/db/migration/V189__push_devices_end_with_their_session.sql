-- SEC-7 (#6): a push device ends with the session that registered it, and never comes back by itself.
--
-- V86 tied push_devices.session_id to user_sessions with ON DELETE SET NULL, and the delivery query
-- treated NULL as "always deliver" (for rows registered before V86). DataRetentionService deletes a
-- session 30 days after it was revoked, so every signed-out or remotely revoked phone went back to
-- receiving the account's pushes a month later. Now:
--  1. revoking a session disables its devices at once (a trigger, so every revoke path is covered:
--     sign-out, "sign out other devices", password reset, account deletion, moderation);
--  2. deleting a session deletes its devices (CASCADE), so a purge can never produce a NULL;
--  3. existing NULL rows, and rows of sessions already revoked, are disabled. The apps re-register on
--     their next start (SEC-7 #7 makes the client fingerprint include the session), which rebinds the
--     device to a live session; the delivery query no longer has a NULL branch.

DO $$
DECLARE
    constraint_name text;
BEGIN
    SELECT c.conname INTO constraint_name
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
    WHERE c.conrelid = 'push_devices'::regclass
      AND c.contype = 'f'
      AND a.attname = 'session_id';
    IF constraint_name IS NOT NULL THEN
        EXECUTE format('ALTER TABLE push_devices DROP CONSTRAINT %I', constraint_name);
    END IF;
END
$$;

ALTER TABLE push_devices
    ADD CONSTRAINT push_devices_session_id_fkey
    FOREIGN KEY (session_id) REFERENCES user_sessions(id) ON DELETE CASCADE;

UPDATE push_devices
SET disabled_at = now(),
    notifications_enabled = false,
    updated_at = now()
WHERE disabled_at IS NULL
  AND (
      session_id IS NULL
      OR EXISTS (SELECT 1 FROM user_sessions s WHERE s.id = push_devices.session_id AND s.revoked_at IS NOT NULL)
  );

CREATE OR REPLACE FUNCTION pynapli_disable_push_devices_of_revoked_session()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    UPDATE push_devices
    SET disabled_at = now(),
        notifications_enabled = false,
        updated_at = now()
    WHERE session_id = NEW.id
      AND disabled_at IS NULL;
    RETURN NEW;
END
$$;

DROP TRIGGER IF EXISTS user_sessions_revoked_disable_push_devices ON user_sessions;

CREATE TRIGGER user_sessions_revoked_disable_push_devices
AFTER UPDATE OF revoked_at ON user_sessions
FOR EACH ROW
WHEN (OLD.revoked_at IS NULL AND NEW.revoked_at IS NOT NULL)
EXECUTE FUNCTION pynapli_disable_push_devices_of_revoked_session();
