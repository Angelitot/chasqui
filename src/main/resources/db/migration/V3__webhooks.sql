CREATE TABLE webhook_endpoints (
    tenant_id    uuid        NOT NULL,
    id           uuid        NOT NULL,
    url          text        NOT NULL,
    description  text,
    status       text        NOT NULL DEFAULT 'enabled',
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    deleted_at   timestamptz,
    CONSTRAINT pk_webhook_endpoints PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_webhook_endpoints_tenants FOREIGN KEY (tenant_id) REFERENCES tenants (id),
    CONSTRAINT ck_webhook_endpoints_status CHECK (status IN ('enabled', 'disabled', 'deleted')),
    CONSTRAINT ck_webhook_endpoints_deleted_at CHECK ((status = 'deleted') = (deleted_at IS NOT NULL)),
    CONSTRAINT ck_webhook_endpoints_url CHECK (char_length(url) <= 2048 AND url ~ '^https?://'),
    CONSTRAINT ck_webhook_endpoints_description CHECK (char_length(description) <= 500)
);

CREATE TABLE webhook_subscriptions (
    tenant_id    uuid        NOT NULL,
    endpoint_id  uuid        NOT NULL,
    event_type   text        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_webhook_subscriptions PRIMARY KEY (tenant_id, endpoint_id, event_type),
    CONSTRAINT fk_webhook_subscriptions_webhook_endpoints
        FOREIGN KEY (tenant_id, endpoint_id) REFERENCES webhook_endpoints (tenant_id, id),
    CONSTRAINT ck_webhook_subscriptions_event_type
        CHECK (char_length(event_type) <= 100 AND event_type ~ '^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)*$')
);
-- Fan-out: endpoints de un tenant suscritos a un tipo.
CREATE INDEX ix_webhook_subscriptions_fanout ON webhook_subscriptions (tenant_id, event_type);

CREATE TABLE webhook_endpoint_secrets (
    tenant_id    uuid        NOT NULL,
    id           uuid        NOT NULL,
    endpoint_id  uuid        NOT NULL,
    ciphertext   bytea       NOT NULL,  -- AES-256-GCM: nonce || cifrado || tag (ADR 0005)
    key_version  smallint    NOT NULL,  -- versión de la clave maestra que lo cifró
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz,           -- NULL: vigente; con fecha: anterior, en periodo de gracia
    CONSTRAINT pk_webhook_endpoint_secrets PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_webhook_endpoint_secrets_webhook_endpoints
        FOREIGN KEY (tenant_id, endpoint_id) REFERENCES webhook_endpoints (tenant_id, id),
    CONSTRAINT ck_webhook_endpoint_secrets_key_version CHECK (key_version > 0)
);
-- Un solo secreto vigente por endpoint.
CREATE UNIQUE INDEX uq_webhook_endpoint_secrets_current
    ON webhook_endpoint_secrets (tenant_id, endpoint_id) WHERE expires_at IS NULL;
