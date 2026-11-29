-- Batch 7: Drop redundant legacy expression GIN index superseded by V4 chunk_tsv generated column & idx_prop_embed_chunk_tsv
DROP INDEX IF EXISTS idx_prop_embed_fts;
