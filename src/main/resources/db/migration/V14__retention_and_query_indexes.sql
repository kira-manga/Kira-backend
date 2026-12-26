-- Replace unused V6 partial retention index with composite (created_at, id) index for SKIP LOCKED batching,
-- and add missing composite indexes for tutorial media checksum deduplication, audit pagination, and v2 catalog artifact lookups.

DROP INDEX idx_completion_requests_retention;
CREATE INDEX idx_completion_requests_retention
    ON completion_requests (created_at, id);

CREATE INDEX idx_tutorial_media_sha256_created
    ON tutorial_media (sha256, created_at DESC, id);

CREATE INDEX idx_audit_log_created_id_desc
    ON audit_log (created_at DESC, id DESC);

CREATE INDEX idx_source_catalog_entries_api_rev_catalog
    ON published_source_catalog_entries (api, source_revision, catalog_id);
