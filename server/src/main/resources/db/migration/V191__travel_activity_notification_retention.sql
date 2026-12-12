-- SEC-7 (#12/#13): retention windows for Travel, interest activity and notifications (PRIVACY_SPEC).
--
-- Travel: a Travel point (travel_locations) is removed 30 days after it ended, and a planned trip
-- (travel_trips) 30 days after its last day; both go at account deletion. A point that a Swipe like still
-- points at (swipe_actions.travel_location_id, and Psync's delivered likes) can't simply be deleted: the
-- FK is ON DELETE SET NULL and a like with no Travel point counts as live forever (SwipeLiveLikeSql), so a
-- like sent in Travel mode, dead 24 h after that trip, would come back. Such a point keeps its row (status
-- and active_until, which is all the like rule reads) but loses every place it held: the city, region,
-- country and both points are scrubbed and location_scrubbed_at is set.
ALTER TABLE travel_locations
    ADD COLUMN IF NOT EXISTS location_scrubbed_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_travel_locations_ended
ON travel_locations (active_until)
WHERE active_until IS NOT NULL AND location_scrubbed_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_travel_trips_ends_on
ON travel_trips (ends_on);

-- Interest activity (profile views, flirts, likes) is hidden from the feed by age already (30/90 days,
-- ActivityRetentionWorker); the rows themselves are now deleted 90 days after they last happened.
CREATE INDEX IF NOT EXISTS idx_activity_events_interest_age
ON activity_events (occurred_at)
WHERE event_type IN ('profile_view', 'flirt', 'swipe_like', 'pineapple_like', 'intro_note');

-- Notifications already handled (sent, skipped or failed) are deleted 90 days after they were queued.
CREATE INDEX IF NOT EXISTS idx_notification_outbox_done_age
ON notification_outbox (created_at)
WHERE status IN ('sent', 'skipped', 'failed');
