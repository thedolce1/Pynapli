-- Swipe 2, slice S2-3 review (N2). A live decision can leave the live set for three reasons, and
-- `rewound_at` alone can't tell them apart: a Rewind, an expired pass retired when a new decision on
-- the same person is recorded (pass recycling, 30 days), and a pass replaced by a like-back from
-- Activity. The data export must not call the last two "rewound".
--   NULL                    = still live, or rewound by the person (Rewind);
--   'pass_expired'          = a pass over 30 days old, retired by a new decision (SwipePassRecycling);
--   'replaced_by_like_back' = a pass replaced by a like-back from Activity.
ALTER TABLE swipe_actions
ADD COLUMN IF NOT EXISTS retired_reason TEXT;

--
-- Rows retired before this migration keep retired_reason NULL, so an expired or like-back-replaced
-- pass from before V146 still exports as "rewound" (no reliable way to tell them apart afterwards).
--
-- NOT VALID, then VALIDATE: the ADD itself does not scan the table, and the validation scan needs only
-- SHARE UPDATE EXCLUSIVE. Flyway runs this file in one transaction, so the ADD's ACCESS EXCLUSIVE lock
-- is still held until commit; the split is the standard shape and lets a later migration move the
-- VALIDATE out on its own. Every existing row has retired_reason NULL, so the validation always passes.
ALTER TABLE swipe_actions
ADD CONSTRAINT swipe_actions_retired_reason_check CHECK (
    retired_reason IS NULL OR (
        rewound_at IS NOT NULL AND retired_reason IN ('pass_expired', 'replaced_by_like_back')
    )
) NOT VALID;

ALTER TABLE swipe_actions VALIDATE CONSTRAINT swipe_actions_retired_reason_check;
