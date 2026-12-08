-- Psync P-8 (founder decision F2; PSYNC_SPEC "Chat Rules", MESSAGING_SPEC "Psync couple group"):
-- a together match opens ONE group conversation holding the couple's two partners and the target,
-- instead of two 1:1 swipe conversations. The together match itself is the consent.
--
-- No backfill: the API has never been deployed, so older together matches keep their two 1:1s.

-- conversations.origin gains 'psync' (the group's origin; never accepted from a client).
ALTER TABLE conversations
DROP CONSTRAINT IF EXISTS conversations_origin_check;

ALTER TABLE conversations
ADD CONSTRAINT conversations_origin_check CHECK (origin IN ('grid', 'swipe', 'intro_note', 'psync'));

-- One group per (couple, target): the same trio matching together again reuses it. The couple is
-- stored low/high so the key does not depend on who initiated the session. The conversation row is
-- kind 'group', origin 'psync', with three conversation_participants rows and no direct_conversations row.
CREATE TABLE psync_match_conversations (
    conversation_id UUID PRIMARY KEY REFERENCES conversations(id) ON DELETE CASCADE,
    partner_low_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    partner_high_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    target_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    -- The session whose together match first made the group (kept if the session row ever goes).
    session_id UUID REFERENCES psync_sessions(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT psync_match_conversations_partner_order_check CHECK (partner_low_user_id < partner_high_user_id),
    CONSTRAINT psync_match_conversations_distinct_check
        CHECK (target_user_id <> partner_low_user_id AND target_user_id <> partner_high_user_id),
    CONSTRAINT psync_match_conversations_trio_key UNIQUE (partner_low_user_id, partner_high_user_id, target_user_id)
);

CREATE INDEX idx_psync_match_conversations_target ON psync_match_conversations(target_user_id);
CREATE INDEX idx_psync_match_conversations_partner_high ON psync_match_conversations(partner_high_user_id);

-- Every MATCH delivery, match moment, Swipe match response and recap row resolves "is this pair half of a
-- together match?" by target (JdbcMessagingPsyncGroupSql.findPsyncTogetherTrio); V65's indexes all start
-- with session_id, so without this each lookup would scan every together row.
CREATE INDEX idx_psync_session_matches_together_target
    ON psync_session_matches (target_user_id)
    WHERE kind = 'together';

-- The new-matches rail for a Psync couple group (ConversationDto.newMatch), keyed on the conversation
-- rather than a match: the target has two matches in the group but exactly one rail item. Same rule as
-- match_inbox_acknowledgements (V115): rail_cleared = true is durable (written for all three people when a
-- message becomes visible, only for its sender while the sender hides from anyone, or for the opener
-- alone when they open a group that already has messages they can see);
-- false records an open of the still-empty group.
CREATE TABLE psync_group_rail_acknowledgements (
    conversation_id UUID NOT NULL REFERENCES psync_match_conversations(conversation_id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    rail_cleared BOOLEAN NOT NULL,
    acknowledged_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (conversation_id, user_id)
);
