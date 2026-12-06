-- =================================================================================
-- V10 (Milestone 3): Multi-User Outer Scrape Job Queue & Coverage Gating Envelopes
-- =================================================================================

-- 1. Outer serialized scrape job queue (1 RUNNING globally; USER capped at 1 active/queued, ADMIN + DAILY_SCHEDULE unrestricted)
CREATE TABLE IF NOT EXISTS scrape_job_requests (
    job_id                BIGSERIAL PRIMARY KEY,
    requested_by_user_id  VARCHAR(64) NOT NULL REFERENCES app_users(user_id) ON DELETE CASCADE,
    status                VARCHAR(24) NOT NULL DEFAULT 'QUEUED',
    bypass_user_limit     BOOLEAN NOT NULL DEFAULT FALSE,
    center_location       VARCHAR(128) NOT NULL,
    center_lat            DOUBLE PRECISION,
    center_lon            DOUBLE PRECISION,
    radius_miles          DOUBLE PRECISION NOT NULL DEFAULT 15.0,
    portal_provider       VARCHAR(32) NOT NULL DEFAULT 'all',
    property_types_json   TEXT NOT NULL DEFAULT '[]',
    max_price             INTEGER NOT NULL DEFAULT 0,
    min_bedrooms          INTEGER NOT NULL DEFAULT 0,
    source                VARCHAR(24) NOT NULL DEFAULT 'MANUAL',
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    started_at            TIMESTAMPTZ,
    finished_at           TIMESTAMPTZ,
    newly_indexed_count   INTEGER NOT NULL DEFAULT 0,
    result_summary        VARCHAR(500),
    error_message         VARCHAR(1000)
);

CREATE INDEX IF NOT EXISTS idx_scrape_jobs_fifo
    ON scrape_job_requests (status, created_at ASC, job_id ASC);

CREATE UNIQUE INDEX IF NOT EXISTS idx_scrape_jobs_one_active_per_user
    ON scrape_job_requests (requested_by_user_id)
    WHERE status IN ('QUEUED', 'RUNNING') AND bypass_user_limit = FALSE;

-- 2. Coverage ledger for geometric + 5-condition filter superset gating
CREATE TABLE IF NOT EXISTS scrape_coverage_envelopes (
    coverage_id           BIGSERIAL PRIMARY KEY,
    center_location       VARCHAR(128) NOT NULL,
    center_lat            DOUBLE PRECISION NOT NULL,
    center_lon            DOUBLE PRECISION NOT NULL,
    radius_miles          DOUBLE PRECISION NOT NULL,
    portal_provider       VARCHAR(32) NOT NULL DEFAULT 'all',
    property_types_json   TEXT NOT NULL DEFAULT '[]',
    max_price             INTEGER NOT NULL DEFAULT 0,
    min_bedrooms          INTEGER NOT NULL DEFAULT 0,
    covered_at            TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_scrape_coverage_recent
    ON scrape_coverage_envelopes (covered_at DESC);
