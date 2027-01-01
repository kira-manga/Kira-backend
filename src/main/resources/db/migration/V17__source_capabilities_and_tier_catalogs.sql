-- V17: per-revision engine capability metadata + immutable per-source signatures + tiered catalogs
-- for cohort-safe OTA delivery (Tier-1 strict schemaVersion=1 and Tier-2 / Catalog v3 schemaVersion=2).

ALTER TABLE source_config_revisions
    ADD COLUMN min_engine_version    INT         NOT NULL DEFAULT 1,
    ADD COLUMN required_capabilities JSONB       NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN source_signature      TEXT        NULL,
    ADD COLUMN source_signing_key_id VARCHAR(64) NULL,
    ADD CONSTRAINT chk_revision_min_engine_version CHECK (min_engine_version >= 1),
    ADD CONSTRAINT chk_revision_required_capabilities_array CHECK (jsonb_typeof(required_capabilities) = 'array'),
    ADD CONSTRAINT chk_revision_source_signature_complete CHECK (
        (source_signature IS NULL AND source_signing_key_id IS NULL)
        OR
        (source_signature IS NOT NULL AND source_signing_key_id IS NOT NULL)
    );

CREATE INDEX idx_revisions_source_tier_published
    ON source_config_revisions (source_config_id, min_engine_version, revision_number DESC)
    WHERE published_at IS NOT NULL;

CREATE TABLE published_tier_catalogs (
    engine_tier               INT         NOT NULL,
    catalog_revision          BIGINT      NOT NULL,
    schema_version            INT         NOT NULL,
    manifest_json             TEXT        NOT NULL,
    manifest_checksum         CHAR(64)    NOT NULL,
    previous_catalog_revision BIGINT      NULL,
    previous_catalog_checksum CHAR(64)    NULL,
    signature_base64          TEXT        NOT NULL,
    signing_key_id            VARCHAR(64) NOT NULL,
    generated_at              TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_published_tier_catalogs PRIMARY KEY (engine_tier, catalog_revision),
    CONSTRAINT fk_published_tier_catalog_document_revision
        FOREIGN KEY (catalog_revision) REFERENCES published_documents (document_revision) ON DELETE RESTRICT,
    CONSTRAINT chk_published_tier_catalog_tier CHECK (engine_tier >= 1),
    CONSTRAINT chk_published_tier_catalog_schema CHECK (schema_version IN (1, 2)),
    CONSTRAINT chk_published_tier_catalog_checksum CHECK (manifest_checksum ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_published_tier_catalog_previous_complete CHECK (
        (previous_catalog_revision IS NULL AND previous_catalog_checksum IS NULL)
        OR
        (previous_catalog_revision IS NOT NULL AND previous_catalog_checksum IS NOT NULL
            AND previous_catalog_revision < catalog_revision
            AND previous_catalog_checksum ~ '^[0-9a-f]{64}$')
    )
);

CREATE INDEX idx_published_tier_catalogs_tier_revision_desc
    ON published_tier_catalogs (engine_tier, catalog_revision DESC);
