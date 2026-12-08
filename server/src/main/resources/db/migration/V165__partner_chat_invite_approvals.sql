-- RT-1 (red team 2026-12-08, consent default): a new person joins a Psync couple group (conversations.origin
-- 'psync') only after EVERY active participant other than the inviter approved them. One row per approver
-- and invite; whether everyone approved is read live from the active participants at each accept, so
-- someone who becomes active later still has to approve. Ordinary threads keep one approval
-- (partner_chat_invites.third_party_status).
CREATE TABLE IF NOT EXISTS partner_chat_invite_approvals (
    invite_id UUID NOT NULL REFERENCES partner_chat_invites(id) ON DELETE CASCADE,
    approver_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    approved_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (invite_id, approver_user_id)
);
