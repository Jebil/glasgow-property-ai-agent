-- Batch 3: Generated FTS tsvector + GIN index on property_embeddings, NOT NULL embedding, stale flag, and composite/partial indexes

DELETE FROM property_embeddings WHERE embedding IS NULL;

ALTER TABLE property_embeddings
    ALTER COLUMN embedding SET NOT NULL;

ALTER TABLE property_embeddings
    ADD COLUMN IF NOT EXISTS chunk_tsv tsvector
        GENERATED ALWAYS AS (to_tsvector('english', chunk_text)) STORED;

ALTER TABLE property_embeddings
    ADD COLUMN IF NOT EXISTS embedding_stale BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS idx_prop_embed_chunk_tsv
    ON property_embeddings USING gin (chunk_tsv);

CREATE INDEX IF NOT EXISTS idx_prop_embed_stale
    ON property_embeddings (listing_id) WHERE embedding_stale = TRUE;

-- Composite & filter indexes on indexed_properties (B3-14)
CREATE INDEX IF NOT EXISTS idx_prop_lower_type_price_beds
    ON indexed_properties (LOWER(property_type), price_gbp, bedrooms);

CREATE INDEX IF NOT EXISTS idx_prop_price_beds
    ON indexed_properties (price_gbp, bedrooms);

CREATE INDEX IF NOT EXISTS idx_prop_metadata_source
    ON indexed_properties (metadata_source);

-- Partial indexes on user_property_state (B3-14)
CREATE INDEX IF NOT EXISTS idx_user_state_shortlisted
    ON user_property_state (listing_id) WHERE shortlisted = TRUE AND hidden = FALSE;

CREATE INDEX IF NOT EXISTS idx_user_state_hidden
    ON user_property_state (listing_id) WHERE hidden = TRUE;

CREATE INDEX IF NOT EXISTS idx_user_state_hr
    ON user_property_state (listing_id) WHERE home_report_valuation_gbp IS NOT NULL;
