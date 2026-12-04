-- S2-4c review: a gender CHANGE (profile editor or support; never the free first set) retires the
-- member's outstanding outgoing likes and Pineapple Likes that have not become a match, so likes
-- banked under one gender can't be cashed in under another. The rows are kept as history with
-- `rewound_at` set and a new retired_reason:
--   'gender_changed' = an unanswered like or Pineapple Like withdrawn when its sender changed gender.
-- Pineapple inventory is not refunded. The V146 CHECK is replaced to admit the new value.
--
-- Same shape as V146: NOT VALID, then VALIDATE (the validation scan needs only SHARE UPDATE
-- EXCLUSIVE; every existing row already satisfies the wider CHECK, so it always passes).
ALTER TABLE swipe_actions
DROP CONSTRAINT IF EXISTS swipe_actions_retired_reason_check;

ALTER TABLE swipe_actions
ADD CONSTRAINT swipe_actions_retired_reason_check CHECK (
    retired_reason IS NULL OR (
        rewound_at IS NOT NULL AND retired_reason IN ('pass_expired', 'replaced_by_like_back', 'gender_changed')
    )
) NOT VALID;

ALTER TABLE swipe_actions VALIDATE CONSTRAINT swipe_actions_retired_reason_check;
