-- V16: drop strict left-prefix duplicate index (V14 added idx_source_catalog_entries_api_rev_catalog),
-- add partial index for open changesets, add ever_published flag on source_configs to replace full
-- scans of published_source_catalog_entries, and add supporting indexes for scheduled retention cleanup.

DROP INDEX IF EXISTS idx_source_catalog_entry_revision;

CREATE INDEX IF NOT EXISTS idx_source_changesets_open
    ON source_changesets (updated_at DESC, id)
    WHERE status = 'open';

CREATE INDEX IF NOT EXISTS idx_source_changesets_discarded_updated
    ON source_changesets (updated_at, id)
    WHERE status = 'discarded';

CREATE INDEX IF NOT EXISTS idx_source_validation_results_validated_at
    ON source_validation_results (validated_at, id);

ALTER TABLE source_configs
    ADD COLUMN ever_published BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE source_configs sc
SET ever_published = TRUE
WHERE EXISTS (
    SELECT 1
    FROM published_source_catalog_entries e
    WHERE e.api = sc.api
);

CREATE INDEX IF NOT EXISTS idx_source_configs_ever_published
    ON source_configs (api)
    WHERE ever_published = TRUE;
