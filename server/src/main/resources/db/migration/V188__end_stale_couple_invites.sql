-- SEC-7 (#3, #8): one-off cleanup for state the new code paths now prevent.
--
-- From now on an unlink resolves every open "invite my partner" chat invite between the two, and a block
-- ends any pending partner-link invite between the pair (ProfileLinkSeveranceSql.kt). Rows written before
-- that are ended here the same way, so an ex can't accept an old chat invite and a blocked person can't
-- keep seeing (or answer) an invite from the person who blocked them.

-- Pending partner-link invites between a blocked pair (either direction): a system decline.
UPDATE user_profile_links l
SET status = 'declined',
    declined_by_user_id = NULL,
    updated_at = now()
WHERE l.status = 'pending'
  AND l.unlinked_at IS NULL
  AND EXISTS (
      SELECT 1 FROM user_blocks b
      WHERE (b.blocker_user_id = l.user_id AND b.blocked_user_id = l.linked_user_id)
         OR (b.blocker_user_id = l.linked_user_id AND b.blocked_user_id = l.user_id)
  );

-- Open partner chat invites whose inviter and invitee are no longer linked to each other.
CREATE TEMP TABLE sec7_stale_partner_chat_invites ON COMMIT DROP AS
SELECT i.id, i.thread_id, i.invited_partner_user_id
FROM partner_chat_invites i
WHERE i.resolved_at IS NULL
  AND NOT EXISTS (
      SELECT 1 FROM user_profile_links l
      WHERE l.status = 'active'
        AND l.unlinked_at IS NULL
        AND l.user_id = i.inviter_user_id
        AND l.linked_user_id = i.invited_partner_user_id
  );

UPDATE partner_chat_invites i
SET partner_status = 'declined',
    resolved_at = now()
FROM sec7_stale_partner_chat_invites s
WHERE i.id = s.id;

UPDATE conversation_participants cp
SET invitation_status = 'declined',
    invitation_responded_at = now(),
    left_at = now()
FROM sec7_stale_partner_chat_invites s
WHERE cp.conversation_id = s.thread_id
  AND cp.user_id = s.invited_partner_user_id
  AND cp.invitation_status = 'invited'
  AND cp.left_at IS NULL;
