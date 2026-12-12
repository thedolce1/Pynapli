-- SEC-4 (#16): a refunded or voided one-time Play purchase (Boost, Pineapple Likes) takes back what it
-- credited.
--
-- 1. The purchase row records the premium_inventory row it credited (NULL for purchases credited before
--    this migration: the clawback then takes from the member's other purchased units of the type), and
--    the void once handled: voided_at is the idempotency mark (one clawback per purchase token, however
--    many notifications arrive), clawed_back_units what was taken back, clawback_deficit what had
--    already been spent and could not be (premium_inventory.quantity never goes below 0).
ALTER TABLE play_store_product_purchases
    ADD COLUMN IF NOT EXISTS inventory_id UUID REFERENCES premium_inventory(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS voided_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS voided_order_id TEXT,
    ADD COLUMN IF NOT EXISTS clawed_back_units INTEGER CHECK (clawed_back_units IS NULL OR clawed_back_units >= 0),
    ADD COLUMN IF NOT EXISTS clawback_deficit INTEGER CHECK (clawback_deficit IS NULL OR clawback_deficit >= 0);

-- Repeat refunders, for review (the deficit is what they kept).
CREATE INDEX IF NOT EXISTS idx_play_store_product_purchases_voided_user
    ON play_store_product_purchases (user_id, voided_at DESC)
    WHERE voided_at IS NOT NULL;

-- 2. A premium_inventory row whose purchase was voided. Rewind and Psync refunds (quantity + 1 by row
--    id) skip it, so a clawed-back unit can never come back.
ALTER TABLE premium_inventory
    ADD COLUMN IF NOT EXISTS voided_at TIMESTAMPTZ;
