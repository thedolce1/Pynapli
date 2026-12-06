-- Psync P-2 H5: auto-pause is retired. A partner's absence (app closed, signal lost, or simply done
-- with the deck) no longer pauses the session: Psync is asynchronous inside its 24-hour window, so the
-- partner still swiping keeps going and decisions resolve at the end. A manual Pause stays.
--
-- Release every session the old presence sweep paused, so no couple is left on a Resume screen the
-- server will never clear. Nothing writes auto_paused_user_id any more; the column (V89) stays for one
-- release so a replica still running the old code during a rolling deploy can't fail on it, and can be
-- dropped by a later migration.
UPDATE psync_sessions
SET status = 'active', auto_paused_user_id = NULL
WHERE status = 'paused'
  AND auto_paused_user_id IS NOT NULL;
