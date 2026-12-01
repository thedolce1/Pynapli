-- Tonight T4a: the venue directory behind venue check-in (PLAYING_TONIGHT_SPEC "Venue check-in (T4)",
-- founder decisions 2026-11-30).
--
-- Venues are PUBLIC BUSINESS DATA ONLY: OpenStreetMap `amenity=swingerclub` places (imported by
-- TonightVenueDatasetLoader, shown to members only after an admin approves them) plus lifestyle bars,
-- sauna clubs and party venues an admin adds. Never private homes or house parties, and no bulk
-- `amenity=nightclub` import. The table is treated as an ODbL derivative database: the app and Legal
-- carry "(c) OpenStreetMap contributors (ODbL)" (docs/THIRD_PARTY_DATA.md).
--
-- No member data lives in these tables except what a member chose to send: a suggestion (whose author
-- is dropped once an admin decides it) and a closure report (stored only as a keyed token, never the
-- member id). T4a exposes no check-ins, counts or rosters.
--
-- T4b note for the check-in table: a check-in says where a member is right now. It must NEVER get a
-- history table, audit trigger or archive copy; rows are deleted when the check-in ends.

CREATE TABLE tonight_venues (
    id UUID PRIMARY KEY,
    source TEXT NOT NULL CHECK (source IN ('osm', 'pynapli')),
    -- OSM identity (node / way / relation + id); NULL for admin-added venues.
    osm_type TEXT NULL CHECK (osm_type IS NULL OR osm_type IN ('node', 'way', 'relation')),
    osm_id BIGINT NULL,
    name TEXT NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
    kind TEXT NOT NULL CHECK (kind IN ('swinger_club', 'lifestyle_bar', 'sauna_club', 'nightclub', 'party_venue')),
    -- The nearest directory city (travel_places), as the Tonight "Just my city" label is derived.
    city_name TEXT NULL,
    country_code TEXT NULL,
    latitude DOUBLE PRECISION NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude DOUBLE PRECISION NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    -- Written with latitude/longitude on every write (the venue's own point: public business data).
    geom GEOGRAPHY(Point, 4326) NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending_review' CHECK (status IN ('pending_review', 'active', 'closed', 'rejected')),
    -- Distinct members who said it closed (tonight_venue_closure_reports). At 3 the venue is flagged
    -- for an admin, never hidden automatically (three accounts must not be able to hide a venue).
    closed_report_count INT NOT NULL DEFAULT 0 CHECK (closed_report_count >= 0),
    closure_flagged_at TIMESTAMPTZ NULL,
    -- The values the latest OSM dataset carries. A dataset never overwrites the live name/point/city
    -- (an admin may have edited them): the admin applies OSM changes by editing.
    osm_name TEXT NULL,
    osm_latitude DOUBLE PRECISION NULL,
    osm_longitude DOUBLE PRECISION NULL,
    -- When the venue was last in a loaded dataset.
    osm_last_seen_at TIMESTAMPTZ NULL,
    -- Flags for an admin, cleared by every admin decision:
    --   osm_changed_at  OSM renamed it or moved it more than 75 m (an active venue goes back to review);
    --   osm_missing_at  it dropped out of the dataset. Set only if no admin decided the venue after it
    --                   was last seen in OSM (a decision made while it was missing already answered it).
    osm_changed_at TIMESTAMPTZ NULL,
    osm_missing_at TIMESTAMPTZ NULL,
    reviewed_by_actor TEXT NULL,
    reviewed_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT tonight_venues_osm_identity CHECK (
        (source = 'osm' AND osm_type IS NOT NULL AND osm_id IS NOT NULL)
        OR (source = 'pynapli' AND osm_type IS NULL AND osm_id IS NULL)
    )
);

CREATE UNIQUE INDEX ux_tonight_venues_osm ON tonight_venues (osm_type, osm_id) WHERE source = 'osm';
-- Nearby lookups only ever read active venues.
CREATE INDEX idx_tonight_venues_active_geom ON tonight_venues USING GIST (geom) WHERE status = 'active';
CREATE INDEX idx_tonight_venues_status ON tonight_venues (status, created_at);

-- The loaded OSM dataset version, so unchanged restarts skip the upsert (as travel_places_dataset).
CREATE TABLE tonight_venues_dataset (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    version TEXT NOT NULL,
    loaded_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- A member suggests a venue by name and city. No coordinates are accepted from members: the admin
-- places an approved venue. city_place_id is the G3-F place search id (TEXT, `dir:<lat>,<lon>` of a
-- directory city, never the member's own point); city_name is that city's label, resolved server-side.
CREATE TABLE tonight_venue_suggestions (
    id UUID PRIMARY KEY,
    -- Dropped (NULL) as soon as an admin decides, and on account deletion.
    suggested_by_user_id UUID NULL REFERENCES users(id) ON DELETE SET NULL,
    name TEXT NOT NULL CHECK (char_length(name) BETWEEN 2 AND 80),
    city_place_id TEXT NOT NULL CHECK (char_length(city_place_id) BETWEEN 1 AND 64),
    city_name TEXT NULL,
    country_code TEXT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('swinger_club', 'lifestyle_bar', 'sauna_club', 'party_venue')),
    website TEXT NULL CHECK (website IS NULL OR char_length(website) <= 300),
    osm_url TEXT NULL CHECK (osm_url IS NULL OR char_length(osm_url) <= 120),
    note TEXT NULL CHECK (note IS NULL OR char_length(note) <= 200),
    status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'approved', 'rejected')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_at TIMESTAMPTZ NULL,
    resulting_venue_id UUID NULL REFERENCES tonight_venues(id) ON DELETE SET NULL
);

CREATE INDEX idx_tonight_venue_suggestions_status ON tonight_venue_suggestions (status, created_at);
CREATE INDEX idx_tonight_venue_suggestions_author
    ON tonight_venue_suggestions (suggested_by_user_id)
    WHERE suggested_by_user_id IS NOT NULL;

-- "This venue has closed". reporter_token is HMAC(K3, member + venue): one report per member per venue,
-- and the member id is never stored. A venue's reports are deleted on any admin decision, after 90 days,
-- and (recomputed per venue) when the member deletes their account.
CREATE TABLE tonight_venue_closure_reports (
    venue_id UUID NOT NULL REFERENCES tonight_venues(id) ON DELETE CASCADE,
    reporter_token TEXT NOT NULL CHECK (char_length(reporter_token) BETWEEN 16 AND 128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (venue_id, reporter_token)
);

-- created_at is stored truncated to the day; reports older than 90 days are swept (and the venue's
-- count decremented) by the Tonight maintenance tick.
CREATE INDEX idx_tonight_venue_closure_reports_created ON tonight_venue_closure_reports (created_at);
