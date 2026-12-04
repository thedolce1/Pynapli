-- S2-4a Swipe mutual match (founder 2026-12-01; SWIPE_IMPLEMENTATION_SPEC "Mutual match (S2-4a)").
--
--   profiles.looking_for          : the member kinds this member wants to meet on Swipe; empty = anyone.
--                                   Swipe's default "Matches you" deals a target only when each side is
--                                   one of the kinds the other looks for (or looks for anyone).
--   discovery_settings.likes_from : "Who can like me": the member kinds allowed to like this member on
--                                   Swipe; empty = anyone. Always enforced, never relaxed, on every plan:
--                                   someone outside it is never dealt this member and a like from them is
--                                   refused as an ineligible target.
--
-- Kinds are the Tonight T2 kinds (TonightMemberKinds; MemberKindSql derives them server-side from
-- profiles.gender and the partner link): couple | single_woman | single_man | single_other. Neither
-- column is ever sent to another member. Additive with defaults, so every existing member keeps
-- today's behaviour (anyone, anyone).
ALTER TABLE profiles
    ADD COLUMN IF NOT EXISTS looking_for text[] NOT NULL DEFAULT '{}';

ALTER TABLE profiles DROP CONSTRAINT IF EXISTS profiles_looking_for_check;
ALTER TABLE profiles
    ADD CONSTRAINT profiles_looking_for_check
        CHECK (looking_for <@ ARRAY['couple', 'single_woman', 'single_man', 'single_other']::text[]);

ALTER TABLE discovery_settings
    ADD COLUMN IF NOT EXISTS likes_from text[] NOT NULL DEFAULT '{}';

ALTER TABLE discovery_settings DROP CONSTRAINT IF EXISTS discovery_settings_likes_from_check;
ALTER TABLE discovery_settings
    ADD CONSTRAINT discovery_settings_likes_from_check
        CHECK (likes_from <@ ARRAY['couple', 'single_woman', 'single_man', 'single_other']::text[]);
