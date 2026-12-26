-- Scoped admin step-up grants (complaint moderation) and complaint/installation persistence tables.

ALTER TABLE admin_step_up_grants DROP CONSTRAINT chk_admin_step_up_scope;
ALTER TABLE admin_step_up_grants
    ADD CONSTRAINT chk_admin_step_up_scope
        CHECK (scope IN ('source-admin-mutation', 'complaint-moderation-mutation'));

CREATE TABLE complaint_installations (
    installation_id    uuid         NOT NULL,
    data_scope_id      uuid         NOT NULL,
    platform           varchar(16)  NOT NULL,
    secret_hash        varchar(255) NOT NULL,
    credential_version bigint       NOT NULL DEFAULT 1,
    status             varchar(24)  NOT NULL DEFAULT 'ACTIVE',
    created_at         timestamptz  NOT NULL,
    updated_at         timestamptz  NOT NULL,
    deleted_at         timestamptz  NULL,
    CONSTRAINT pk_complaint_installations PRIMARY KEY (installation_id),
    CONSTRAINT chk_complaint_installations_platform CHECK (platform IN ('ANDROID', 'IOS')),
    CONSTRAINT chk_complaint_installations_version CHECK (credential_version >= 1),
    CONSTRAINT chk_complaint_installations_status CHECK (status IN ('ACTIVE', 'DELETION_PENDING', 'DELETED', 'RETIRED'))
);

CREATE INDEX idx_complaint_installations_scope
    ON complaint_installations (data_scope_id, status);

CREATE TABLE complaints (
    id                 uuid          NOT NULL,
    data_scope_id      uuid          NOT NULL,
    kind               varchar(16)   NOT NULL,
    status             varchar(24)   NOT NULL,
    ownership          varchar(24)   NOT NULL,
    owner_reference    uuid          NULL,
    type               varchar(24)   NULL,
    subject            varchar(800)  NULL,
    body               varchar(4000) NULL,
    notice_key         varchar(96)   NULL,
    reply_to_id        uuid          NULL,
    app_version        varchar(256)  NULL,
    platform           varchar(16)   NULL,
    os_version         varchar(512)  NULL,
    manufacturer       varchar(512)  NULL,
    device_model       varchar(512)  NULL,
    closure_reason     varchar(2000) NULL,
    closed_at          timestamptz   NULL,
    closure_provenance varchar(16)   NULL,
    closure_actor_id   uuid          NULL,
    version            bigint        NOT NULL DEFAULT 1,
    created_at         timestamptz   NOT NULL,
    updated_at         timestamptz   NOT NULL,
    CONSTRAINT pk_complaints PRIMARY KEY (id),
    CONSTRAINT fk_complaints_owner
        FOREIGN KEY (owner_reference) REFERENCES complaint_installations (installation_id) ON DELETE RESTRICT,
    CONSTRAINT fk_complaints_closure_actor
        FOREIGN KEY (closure_actor_id) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT chk_complaints_kind CHECK (kind IN ('REPORT', 'REPLY', 'NOTICE')),
    CONSTRAINT chk_complaints_status CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED', 'PLANNED', 'PINNED', 'NOT_PLANNED')),
    CONSTRAINT chk_complaints_ownership CHECK (ownership IN ('INSTALLATION', 'SYSTEM')),
    CONSTRAINT chk_complaints_type CHECK (type IS NULL OR type IN ('TECHNICAL', 'LANGUAGES', 'SITES_ADD', 'SITE_ERROR', 'FEATURES', 'CUSTOM')),
    CONSTRAINT chk_complaints_platform CHECK (platform IS NULL OR platform IN ('ANDROID', 'IOS')),
    CONSTRAINT chk_complaints_closure_prov CHECK (closure_provenance IS NULL OR closure_provenance = 'ADMIN'),
    CONSTRAINT chk_complaints_version CHECK (version >= 1),
    CONSTRAINT chk_complaints_updated_ge_created CHECK (updated_at >= created_at),
    CONSTRAINT chk_complaints_notice_shape CHECK (
        (kind = 'NOTICE' AND ownership = 'SYSTEM' AND owner_reference IS NULL AND status = 'PINNED' AND notice_key IS NOT NULL AND type IS NULL)
        OR
        (kind IN ('REPORT', 'REPLY') AND ownership = 'INSTALLATION' AND owner_reference IS NOT NULL AND type IS NOT NULL AND body IS NOT NULL AND platform IS NOT NULL)
    ),
    CONSTRAINT chk_complaints_closure_shape CHECK (
        (status = 'CLOSED' AND closure_reason IS NOT NULL AND closed_at IS NOT NULL AND closure_provenance = 'ADMIN' AND closure_actor_id IS NOT NULL)
        OR
        (status <> 'CLOSED' AND closure_reason IS NULL AND closed_at IS NULL AND closure_provenance IS NULL AND closure_actor_id IS NULL)
    )
);

CREATE INDEX idx_complaints_scope_updated_id
    ON complaints (data_scope_id, updated_at DESC, id DESC);
CREATE INDEX idx_complaints_owner_updated_id
    ON complaints (owner_reference, data_scope_id, updated_at DESC, id DESC);
CREATE INDEX idx_complaints_scope_kind
    ON complaints (data_scope_id, kind);

CREATE TABLE complaint_idempotency_records (
    actor_kind        varchar(16)  NOT NULL,
    actor_id          uuid         NOT NULL,
    data_scope_id     uuid         NOT NULL,
    idempotency_key   uuid         NOT NULL,
    operation         varchar(32)  NOT NULL,
    fingerprint       varchar(64)  NOT NULL,
    target_ids_json   text         NOT NULL,
    outcome           varchar(16)  NOT NULL,
    original_status   int          NOT NULL,
    problem_code      varchar(64)  NULL,
    response_location varchar(256) NULL,
    response_etag     varchar(128) NULL,
    response_body     text         NULL,
    created_at        timestamptz  NOT NULL,
    expires_at        timestamptz  NOT NULL,
    CONSTRAINT pk_complaint_idempotency PRIMARY KEY (actor_kind, actor_id, data_scope_id, idempotency_key),
    CONSTRAINT chk_complaint_idemp_actor CHECK (actor_kind IN ('ADMIN', 'INSTALLATION')),
    CONSTRAINT chk_complaint_idemp_outcome CHECK (outcome IN ('APPLIED', 'REJECTED'))
);

CREATE INDEX idx_complaint_idempotency_expiry
    ON complaint_idempotency_records (expires_at);
