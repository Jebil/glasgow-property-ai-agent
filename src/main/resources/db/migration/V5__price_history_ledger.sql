-- P3-03: Multi-event property price history ledger replacing single previous_price_gbp snapshot

CREATE TABLE IF NOT EXISTS property_price_history (
    id                BIGSERIAL PRIMARY KEY,
    listing_id        VARCHAR(255) NOT NULL REFERENCES indexed_properties(listing_id) ON DELETE CASCADE,
    price_gbp         INTEGER NOT NULL,
    previous_price_gbp INTEGER,
    price_qualifier   VARCHAR(64),
    event_type        VARCHAR(32) NOT NULL,
    recorded_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_price_history_listing_time
    ON property_price_history (listing_id, recorded_at DESC, id DESC);

INSERT INTO property_price_history (listing_id, price_gbp, previous_price_gbp, price_qualifier, event_type, recorded_at)
SELECT p.listing_id,
       p.price_gbp,
       p.previous_price_gbp,
       LEFT(p.price_qualifier, 64),
       CASE
           WHEN p.previous_price_gbp IS NOT NULL AND p.previous_price_gbp > p.price_gbp THEN 'PRICE_DROP'
           ELSE 'LISTED'
       END,
       COALESCE(p.price_changed_at, p.indexed_at, NOW())
FROM indexed_properties p
WHERE p.price_gbp > 0
  AND NOT EXISTS (
      SELECT 1 FROM property_price_history h WHERE h.listing_id = p.listing_id
  );
