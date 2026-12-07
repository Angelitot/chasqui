CREATE TABLE deliveries (
    tenant_id            uuid        NOT NULL,
    id                   uuid        NOT NULL,
    event_id             uuid        NOT NULL,
    endpoint_id          uuid        NOT NULL,
    status               text        NOT NULL DEFAULT 'pending',
    available_at         timestamptz NOT NULL DEFAULT now(),
    attempt_count        integer     NOT NULL DEFAULT 0,  -- total histórico; numera intentos y sirve de fencing
    cycle_attempt_count  integer     NOT NULL DEFAULT 0,  -- intentos desde el último reprocesamiento
    replay_count         integer     NOT NULL DEFAULT 0,
    dead_reason          text,
    last_attempt_at      timestamptz,
    completed_at         timestamptz,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_deliveries PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_deliveries_events FOREIGN KEY (tenant_id, event_id) REFERENCES events (tenant_id, id),
    CONSTRAINT fk_deliveries_webhook_endpoints
        FOREIGN KEY (tenant_id, endpoint_id) REFERENCES webhook_endpoints (tenant_id, id),
    CONSTRAINT uq_deliveries_event_endpoint UNIQUE (tenant_id, event_id, endpoint_id),
    CONSTRAINT ck_deliveries_status
        CHECK (status IN ('pending', 'in_flight', 'succeeded', 'dead', 'canceled')),
    CONSTRAINT ck_deliveries_counts CHECK (
        attempt_count >= 0 AND replay_count >= 0
        AND cycle_attempt_count BETWEEN 0 AND attempt_count),
    CONSTRAINT ck_deliveries_dead_reason CHECK (
        (status = 'dead') = (dead_reason IS NOT NULL)
        AND (dead_reason IS NULL
             OR dead_reason IN ('attempts_exhausted', 'permanent_failure', 'endpoint_disabled'))),
    CONSTRAINT ck_deliveries_completed_at
        CHECK ((status IN ('succeeded', 'dead', 'canceled')) = (completed_at IS NOT NULL))
);
-- Reclamo de trabajo (ADR 0006): solo filas vivas, ordenadas por disponibilidad.
CREATE INDEX ix_deliveries_claimable ON deliveries (available_at)
    WHERE status IN ('pending', 'in_flight');
-- Listado por endpoint y cola de fallidos.
CREATE INDEX ix_deliveries_endpoint ON deliveries (tenant_id, endpoint_id, id);
CREATE INDEX ix_deliveries_dead ON deliveries (tenant_id, id) WHERE status = 'dead';

CREATE TABLE delivery_attempts (
    tenant_id              uuid        NOT NULL,
    delivery_id            uuid        NOT NULL,
    attempt_number         integer     NOT NULL,
    outcome                text        NOT NULL DEFAULT 'in_progress',
    started_at             timestamptz NOT NULL DEFAULT now(),
    finished_at            timestamptz,
    destination_ip         inet,
    response_status        smallint,
    response_body_excerpt  text,        -- truncado (ADR 0003)
    error_kind             text,
    error_detail           text,
    duration_ms            integer,
    CONSTRAINT pk_delivery_attempts PRIMARY KEY (tenant_id, delivery_id, attempt_number),
    CONSTRAINT fk_delivery_attempts_deliveries
        FOREIGN KEY (tenant_id, delivery_id) REFERENCES deliveries (tenant_id, id),
    CONSTRAINT ck_delivery_attempts_attempt_number CHECK (attempt_number >= 1),
    CONSTRAINT ck_delivery_attempts_outcome CHECK (outcome IN (
        'in_progress', 'succeeded', 'retryable_failure', 'permanent_failure',
        'lease_expired', 'not_sent')),
    CONSTRAINT ck_delivery_attempts_finished_at CHECK ((outcome = 'in_progress') = (finished_at IS NULL)),
    CONSTRAINT ck_delivery_attempts_response_status
        CHECK (response_status IS NULL OR response_status BETWEEN 100 AND 599),
    CONSTRAINT ck_delivery_attempts_error_kind CHECK (error_kind IS NULL OR error_kind IN (
        'timeout', 'connection', 'dns', 'tls', 'http_status', 'redirect',
        'destination_blocked', 'endpoint_disabled', 'endpoint_deleted')),
    CONSTRAINT ck_delivery_attempts_excerpts CHECK (
        char_length(response_body_excerpt) <= 1024 AND char_length(error_detail) <= 1000),
    CONSTRAINT ck_delivery_attempts_duration CHECK (duration_ms IS NULL OR duration_ms >= 0)
);
