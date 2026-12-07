CREATE TABLE events (
    tenant_id        uuid        NOT NULL,
    id               uuid        NOT NULL,
    event_type       text        NOT NULL,
    payload          jsonb       NOT NULL,
    idempotency_key  text        NOT NULL,
    request_hash     bytea       NOT NULL,  -- SHA-256 del cuerpo HTTP original (ADR 0003)
    created_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_events PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_events_tenants FOREIGN KEY (tenant_id) REFERENCES tenants (id),
    CONSTRAINT uq_events_tenant_idempotency_key UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT ck_events_event_type
        CHECK (char_length(event_type) <= 100 AND event_type ~ '^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)*$'),
    CONSTRAINT ck_events_payload CHECK (jsonb_typeof(payload) = 'object'),
    CONSTRAINT ck_events_idempotency_key CHECK (idempotency_key ~ '^[\x21-\x7E]{1,255}$'),
    CONSTRAINT ck_events_request_hash CHECK (octet_length(request_hash) = 32)
);
-- Listado filtrado por tipo; el listado general usa la PK.
CREATE INDEX ix_events_tenant_type ON events (tenant_id, event_type, id);
