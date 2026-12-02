-- Swipe 2, slice S2-1 review (SWIPE_IMPLEMENTATION_SPEC "Viewed Me from Swipe").
--
-- The linked partner whose mini was actually on the dealt card, after the owner's partner_visibility,
-- hides, blocks both ways and "Hide from people you know" were applied at deal time. NULL when the card
-- showed no partner. A profile opened from Swipe leaves no Viewed Me row only for the dealt person or
-- this exact partner, so the claim can't cover a partner the viewer was never shown. No foreign key:
-- the table is pruned within days (SwipeDeckPruneWorker) and users are soft-deleted.
ALTER TABLE swipe_deck_cards
ADD COLUMN IF NOT EXISTS shown_partner_user_id UUID;

-- "Was this partner shown to this viewer in the last 24 hours?" (JdbcRecentlyDealtLookup).
CREATE INDEX IF NOT EXISTS idx_swipe_deck_cards_viewer_shown_partner
ON swipe_deck_cards (viewer_user_id, shown_partner_user_id, dealt_at)
WHERE shown_partner_user_id IS NOT NULL;
