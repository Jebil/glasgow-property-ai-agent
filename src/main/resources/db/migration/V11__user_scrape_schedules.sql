-- =================================================================================
-- V11 (Milestone 4): Per-User Daily Scrape Schedules + Optional Future household_id
-- =================================================================================

-- 1. Keep app_users schema open for optional future household sharing (strict 1-user isolation by default)
ALTER TABLE app_users
    ADD COLUMN IF NOT EXISTS household_id VARCHAR(64);

CREATE INDEX IF NOT EXISTS idx_app_users_household
    ON app_users (household_id)
    WHERE household_id IS NOT NULL;

-- 2. Single consolidated recurring daily schedule target per user
CREATE TABLE IF NOT EXISTS user_scrape_schedules (
    user_id               VARCHAR(64) PRIMARY KEY REFERENCES app_users(user_id) ON DELETE CASCADE,
    enabled               BOOLEAN NOT NULL DEFAULT TRUE,
    run_hour_uk           INTEGER NOT NULL DEFAULT 4,
    center_location       VARCHAR(128) NOT NULL,
    center_lat            DOUBLE PRECISION,
    center_lon            DOUBLE PRECISION,
    radius_miles          DOUBLE PRECISION NOT NULL DEFAULT 15.0,
    portal_provider       VARCHAR(32) NOT NULL DEFAULT 'all',
    property_types_json   TEXT NOT NULL DEFAULT '["Detached","Semi-Detached","Bungalow"]',
    max_price             INTEGER NOT NULL DEFAULT 0,
    min_bedrooms          INTEGER NOT NULL DEFAULT 0,
    last_triggered_on     DATE,
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_user_scrape_schedules_enabled
    ON user_scrape_schedules (enabled)
    WHERE enabled = TRUE;
