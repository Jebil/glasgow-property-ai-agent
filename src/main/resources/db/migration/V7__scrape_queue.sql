-- DB-backed two-phase scrape queue tracking discovered listings through QUEUED -> IN_PROGRESS -> COMPLETED / FAILED

CREATE TABLE IF NOT EXISTS scrape_queue (
    listing_id       VARCHAR(64) PRIMARY KEY,
    portal           VARCHAR(32) NOT NULL,
    status           VARCHAR(24) NOT NULL DEFAULT 'QUEUED',
    corridor_name    VARCHAR(128) NOT NULL DEFAULT '',
    corridor_idx     INTEGER NOT NULL DEFAULT 1,
    total_corridors  INTEGER NOT NULL DEFAULT 1,
    human_page       INTEGER NOT NULL DEFAULT 1,
    center_location  VARCHAR(128) NOT NULL DEFAULT 'Glasgow Central',
    radius_miles     DOUBLE PRECISION NOT NULL DEFAULT 15.0,
    address          VARCHAR(255),
    price_gbp        INTEGER NOT NULL DEFAULT 0,
    property_type    VARCHAR(64),
    bedrooms         INTEGER NOT NULL DEFAULT 0,
    candidate_json   TEXT NOT NULL,
    attempts         INTEGER NOT NULL DEFAULT 0,
    last_error       VARCHAR(1000),
    discovered_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    started_at       TIMESTAMP WITH TIME ZONE,
    completed_at     TIMESTAMP WITH TIME ZONE,
    updated_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_scrape_queue_status_discovered
    ON scrape_queue (status, discovered_at ASC, listing_id ASC);
