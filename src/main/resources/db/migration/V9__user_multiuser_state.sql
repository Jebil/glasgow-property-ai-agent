-- =================================================================================
-- V9 (Milestone 2): Strictly Private Per-User State, Comments, Saved Target Stations
-- & Synced User Preferences
-- =================================================================================

-- 1. Guarantee local-admin exists before attaching foreign keys on legacy rows
INSERT INTO app_users (user_id, email, display_name, role)
VALUES ('local-admin', 'local-admin@localhost', 'Local Admin', 'ADMIN')
ON CONFLICT (user_id) DO NOTHING;

-- 2. Migrate user_property_state PK from (listing_id) to (user_id, listing_id)
ALTER TABLE user_property_state
    ADD COLUMN IF NOT EXISTS user_id VARCHAR(64) NOT NULL DEFAULT 'local-admin';

ALTER TABLE user_property_state
    DROP CONSTRAINT IF EXISTS user_property_state_pkey;

ALTER TABLE user_property_state
    DROP CONSTRAINT IF EXISTS pk_user_property_state;

ALTER TABLE user_property_state
    ADD CONSTRAINT pk_user_property_state PRIMARY KEY (user_id, listing_id);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'fk_user_prop_state_user'
    ) THEN
        ALTER TABLE user_property_state
            ADD CONSTRAINT fk_user_prop_state_user
            FOREIGN KEY (user_id) REFERENCES app_users(user_id) ON DELETE CASCADE;
    END IF;
END $$;

DROP INDEX IF EXISTS idx_user_prop_shortlist_hidden;
DROP INDEX IF EXISTS idx_user_state_shortlisted;
DROP INDEX IF EXISTS idx_user_state_hidden;
DROP INDEX IF EXISTS idx_user_state_hr;

CREATE INDEX IF NOT EXISTS idx_user_prop_user_shortlist_hidden
    ON user_property_state (user_id, shortlisted, hidden);

CREATE INDEX IF NOT EXISTS idx_user_state_user_shortlisted
    ON user_property_state (user_id, listing_id)
    WHERE shortlisted = TRUE AND hidden = FALSE;

CREATE INDEX IF NOT EXISTS idx_user_state_user_hidden
    ON user_property_state (user_id, listing_id)
    WHERE hidden = TRUE;

CREATE INDEX IF NOT EXISTS idx_user_state_user_hr
    ON user_property_state (user_id, listing_id)
    WHERE home_report_valuation_gbp IS NOT NULL;

-- 3. Multi-entry timestamped private comments per (user_id, listing_id)
CREATE TABLE IF NOT EXISTS user_property_comments (
    id          BIGSERIAL PRIMARY KEY,
    user_id     VARCHAR(64) NOT NULL REFERENCES app_users(user_id) ON DELETE CASCADE,
    listing_id  VARCHAR(255) NOT NULL,
    body        TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_user_prop_comments_lookup
    ON user_property_comments (user_id, listing_id, created_at DESC, id DESC);

-- Backfill existing non-blank viewing_notes into initial timestamped comments once
INSERT INTO user_property_comments (user_id, listing_id, body, created_at, updated_at)
SELECT s.user_id, s.listing_id, BTRIM(s.viewing_notes), s.updated_at, s.updated_at
FROM user_property_state s
WHERE s.viewing_notes IS NOT NULL
  AND BTRIM(s.viewing_notes) <> ''
  AND NOT EXISTS (
      SELECT 1 FROM user_property_comments c
      WHERE c.user_id = s.user_id AND c.listing_id = s.listing_id
  );

-- 4. Per-user saved target stations (multiple presets + max 1 default per user)
CREATE TABLE IF NOT EXISTS user_saved_stations (
    id                BIGSERIAL PRIMARY KEY,
    user_id           VARCHAR(64) NOT NULL REFERENCES app_users(user_id) ON DELETE CASCADE,
    label             VARCHAR(64) NOT NULL,
    station_name      VARCHAR(128) NOT NULL,
    transport_modes   VARCHAR(64) NOT NULL DEFAULT 'Train,Subway,Bus',
    max_commute_mins  INTEGER NOT NULL DEFAULT 45,
    is_default        BOOLEAN NOT NULL DEFAULT FALSE,
    sort_order        INTEGER NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_user_saved_stations_one_default
    ON user_saved_stations (user_id)
    WHERE is_default = TRUE;

CREATE INDEX IF NOT EXISTS idx_user_saved_stations_user
    ON user_saved_stations (user_id, sort_order ASC, id ASC);

-- 5. Per-user search preferences synced across devices
CREATE TABLE IF NOT EXISTS user_preferences (
    user_id                      VARCHAR(64) PRIMARY KEY REFERENCES app_users(user_id) ON DELETE CASCADE,
    center_location              VARCHAR(128) NOT NULL DEFAULT 'Glasgow Central',
    radius_miles                 DOUBLE PRECISION NOT NULL DEFAULT 15.0,
    max_door_commute_mins        INTEGER NOT NULL DEFAULT 45,
    transport_modes_json         TEXT NOT NULL DEFAULT '["Train","Subway","Bus"]',
    min_services_per_hour        INTEGER NOT NULL DEFAULT 2,
    second_center_location       VARCHAR(128) NOT NULL DEFAULT '',
    max_second_commute_mins      INTEGER NOT NULL DEFAULT 45,
    second_transport_modes_json  TEXT NOT NULL DEFAULT '["Train","Subway","Bus"]',
    max_price                    INTEGER NOT NULL DEFAULT 500000,
    min_bedrooms                 INTEGER NOT NULL DEFAULT 1,
    property_types_json          TEXT NOT NULL DEFAULT '["Detached","Semi-Detached","Bungalow"]',
    portal_provider              VARCHAR(32) NOT NULL DEFAULT 'rightmove',
    require_free_station_parking BOOLEAN NOT NULL DEFAULT FALSE,
    require_step_free_category_a BOOLEAN NOT NULL DEFAULT FALSE,
    offers_over_premium_pct      INTEGER,
    deposit_pct                  INTEGER NOT NULL DEFAULT 15,
    first_time_buyer             BOOLEAN NOT NULL DEFAULT FALSE,
    additional_dwelling          BOOLEAN NOT NULL DEFAULT FALSE,
    max_upfront_cash_gbp         INTEGER NOT NULL DEFAULT 0,
    dynamic_criteria_json        TEXT,
    theme                        VARCHAR(16) NOT NULL DEFAULT 'light',
    updated_at                   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
