# ADR 0002: Modelo de datos

- **Estado**: Aceptado
- **Fecha**: 2026-12-07

## Contexto

Chasqui guarda eventos recibidos por API, los entrega a los endpoints de webhook que cada tenant suscribió por tipo de evento y registra cada intento. La tabla de entregas es también la cola de trabajo: un pool de workers toma entregas con `FOR UPDATE SKIP LOCKED` (ver ADR 0006). La semántica de entrega está en el ADR 0003.

Restricciones que ya fija `CLAUDE.md`: PostgreSQL 17 (ADR 0001), Spring JDBC sin JPA, migraciones Flyway inmutables, constraints con nombre explícito, fechas `timestamptz` en UTC, e idempotencia con `INSERT ... ON CONFLICT DO NOTHING RETURNING`.

## Decisiones

### D1. Identificadores: UUIDv7 generado en la aplicación

- **A. UUIDv7 (recomendada).** Ordenado por tiempo, así que los índices B-tree crecen por el borde derecho y la paginación por `id` sigue el orden de creación. Sus 74 bits aleatorios lo hacen impracticable de adivinar, y puede exponerse en la API sin un segundo identificador. Costos: 16 bytes por clave; PostgreSQL 17 no tiene `uuidv7()` (llega en la 18), así que se genera en Java, y el JDK 21 tampoco lo trae; revela el instante de creación.
- **B. `bigint` identity.** Más compacto y nativo. Costos: es secuencial y enumerable, así que exigiría un segundo identificador público y un índice más por tabla.

Se adopta A porque un solo identificador sirve como clave, como cursor y como id público.

**Generación (decidido): una librería, no una implementación propia.** Se usa `com.fasterxml.uuid:java-uuid-generator` **5.2.0** (Apache-2.0), la última versión en Maven Central el 2026-12-07. Su única dependencia obligatoria es `slf4j-api`, que el proyecto ya tiene. El BOM de Spring Boot no la gestiona, así que la versión se fija en el `pom.xml`. La alternativa revisada, `com.github.f4b6a3:uuid-creator` 6.1.1 (MIT, sin dependencias), también tiene actividad reciente; se prefiere la primera por tener la publicación más nueva y un jar menor.

Se usa `Generators.timeBasedEpochRandomGenerator()`, que genera bits aleatorios nuevos en cada id. **No** se usa `timeBasedEpochGenerator()`: dentro de un mismo milisegundo suma 1 al id anterior, y quien conozca un id podría deducir sus vecinos (ADR 0005). Costo: los ids de un mismo milisegundo no quedan en orden de creación.

### D2. El tenant forma parte de la clave primaria

- **A. Clave compuesta `(tenant_id, id)` en toda tabla de un tenant (recomendada).** Las FK compuestas impiden por construcción que una entrega apunte al evento o al endpoint de otro tenant. El índice de la PK sirve además para listar por tenant en orden de `id`. Costos: FK y joins más anchos, y toda consulta debe llevar `tenant_id`. El worker ya lo tiene, porque lo devuelve la fila que reclama.
- **B. PK simple `id` y filtro por `tenant_id` en las consultas.** Es lo convencional. Costos: el aislamiento depende solo del código; para FK compuestas haría falta un `UNIQUE (id, tenant_id)` extra por tabla, y otro índice `(tenant_id, id)` para listar.

Se recomienda A: el aislamiento entre tenants es un requisito de seguridad (ADR 0005), y aquí lo hace cumplir la base sin índices extra.

### D3. La cola es la propia tabla `deliveries`

- **A. Estado y momento de disponibilidad en `deliveries` (recomendada).** Hay una sola fuente de verdad, sin sincronizar dos tablas. Un índice parcial sobre las filas pendientes mantiene acotado el reclamo. Costos: la tabla de historial recibe actualizaciones frecuentes (bloat y trabajo de autovacuum), a vigilar con métricas.
- **B. Tabla `delivery_jobs` aparte, que se borra al terminar.** La tabla caliente queda pequeña. Costos: dos escrituras por transición, mantener ambas consistentes en la misma transacción, y más código.

Se recomienda A por simplicidad. Si las métricas muestran un problema de bloat, el cambio a B se registraría en un ADR nuevo.

### D4. Estados como `text` con `CHECK` con nombre, no `ENUM`

- **A. `text` + `CHECK` (recomendada).** Agregar un estado es una migración que reemplaza el constraint. El error de violación nombra el constraint.
- **B. `CREATE TYPE ... AS ENUM`.** Más compacto y autodocumentado. Costos: no se pueden quitar ni renombrar valores fácilmente, y un valor agregado con `ALTER TYPE ... ADD VALUE` no puede usarse en la misma transacción que lo crea, lo que complica las migraciones de Flyway.

### D5. El payload del evento se guarda como `jsonb`

- **A. `jsonb` (recomendada).** Valida que sea JSON, permite consultar y se comprime vía TOAST. Costos: normaliza el texto (orden de claves, espacios, claves duplicadas), así que el receptor recibe un JSON equivalente, no los mismos bytes que envió el cliente.
- **B. `bytea` con los bytes originales.** Fidelidad exacta. Costos: no valida ni permite consultar.

Se recomienda A. La idempotencia compara un hash de los bytes originales (ADR 0003), no el `jsonb`, así que la normalización no afecta esa comparación.

## Convenciones

- Nombres: `pk_<tabla>`, `fk_<tabla>_<referida>`, `uq_<tabla>_<columnas>`, `ck_<tabla>_<regla>`, `ix_<tabla>_<columnas>`.
- Fechas `timestamptz` con `DEFAULT now()`: se toma el reloj de PostgreSQL, que es el único que se usa para comparar tiempos (leases y reintentos). Java usa `Instant`, y la sesión JDBC debe correr en UTC.
- `updated_at` lo escribe cada `UPDATE`, sin triggers.
- Ninguna tabla se borra físicamente desde la API: endpoints y claves se marcan (`deleted`, `revoked_at`). La purga por retención es una pregunta abierta.

## Estados

**Evento: sin estado persistido.** El evento es un hecho inmutable. Sus entregas se crean en la misma transacción que lo inserta, así que no tiene estados intermedios. Lo que la API muestre sobre su progreso se calcula desde sus entregas, para no actualizar la fila del evento en cada intento (contención).

**Entrega** (`deliveries.status`):

| Estado | Significado | `available_at` | Transiciones |
|---|---|---|---|
| `pending` | Espera su primer intento o el siguiente reintento | Cuándo puede tomarse | `in_flight`, `dead` (endpoint deshabilitado), `canceled` |
| `in_flight` | Un worker la tomó y tiene el lease | Cuándo vence el lease | `succeeded`, `pending` (reintento), `dead`, `in_flight` (lease vencido, la toma otro worker), `canceled` |
| `succeeded` | Algún intento recibió 2xx | Sin uso | Final |
| `dead` | Fallo permanente, intentos agotados o endpoint deshabilitado (`dead_reason`) | Sin uso | `pending` (reprocesar por API), `succeeded` (éxito tardío, ADR 0006) |
| `canceled` | El endpoint se eliminó antes de entregar | Sin uso | Final |

**Intento** (`delivery_attempts.outcome`):

| Resultado | Significado |
|---|---|
| `in_progress` | Se creó al reclamar la entrega; el envío está en curso |
| `succeeded` | Respuesta 2xx |
| `retryable_failure` | Error reintentable (ADR 0003) |
| `permanent_failure` | Error no reintentable, incluido un destino bloqueado por la regla anti-SSRF |
| `lease_expired` | El worker no informó antes de que venciera su lease; lo marca quien reclama. Si el worker tardío termina, lo reemplaza con el resultado real |
| `not_sent` | No se envió: el endpoint estaba deshabilitado o eliminado al momento del envío |

## SQL aprobado (las migraciones se crean al implementar)

### V2__tenants_y_api_keys.sql

```sql
CREATE TABLE tenants (
    id          uuid        NOT NULL,
    name        text        NOT NULL,
    status      text        NOT NULL DEFAULT 'active',
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_tenants PRIMARY KEY (id),
    CONSTRAINT ck_tenants_status CHECK (status IN ('active', 'suspended')),
    CONSTRAINT ck_tenants_name CHECK (char_length(name) BETWEEN 1 AND 200)
);

CREATE TABLE api_keys (
    tenant_id   uuid        NOT NULL,
    id          uuid        NOT NULL,
    name        text        NOT NULL,
    key_hash    bytea       NOT NULL,  -- SHA-256 de la clave completa (ADR 0005)
    key_hint    text        NOT NULL,  -- primeros caracteres, para reconocerla en listados
    created_at  timestamptz NOT NULL DEFAULT now(),
    expires_at  timestamptz,
    revoked_at  timestamptz,
    CONSTRAINT pk_api_keys PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_api_keys_tenants FOREIGN KEY (tenant_id) REFERENCES tenants (id),
    CONSTRAINT uq_api_keys_key_hash UNIQUE (key_hash),
    CONSTRAINT ck_api_keys_key_hash CHECK (octet_length(key_hash) = 32),
    CONSTRAINT ck_api_keys_name CHECK (char_length(name) BETWEEN 1 AND 100),
    CONSTRAINT ck_api_keys_expires_at CHECK (expires_at IS NULL OR expires_at > created_at)
);
```

### V3__webhooks.sql

```sql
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
```

### V4__eventos.sql

```sql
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
```

### V5__entregas_e_intentos.sql

```sql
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
```

### Inserción idempotente con fan-out (una transacción)

```sql
-- 1. Insertar el evento; si la clave ya existe, no devuelve fila.
INSERT INTO events (tenant_id, id, event_type, payload, idempotency_key, request_hash)
VALUES (:tenant_id, :event_id, :event_type, :payload::jsonb, :idempotency_key, :request_hash)
ON CONFLICT ON CONSTRAINT uq_events_tenant_idempotency_key DO NOTHING
RETURNING id, created_at;

-- 2a. Sin fila: leer el existente y comparar request_hash (respuesta repetida o 422, ADR 0003).
SELECT id, event_type, created_at, request_hash
FROM events WHERE tenant_id = :tenant_id AND idempotency_key = :idempotency_key;

-- 2b. Con fila: endpoints habilitados y suscritos, y una entrega por cada uno (ids UUIDv7 desde Java).
SELECT s.endpoint_id
FROM webhook_subscriptions s
JOIN webhook_endpoints e ON e.tenant_id = s.tenant_id AND e.id = s.endpoint_id
WHERE s.tenant_id = :tenant_id AND s.event_type = :event_type AND e.status = 'enabled';

INSERT INTO deliveries (tenant_id, id, event_id, endpoint_id) VALUES (...), (...);
```

`ON CONFLICT ON CONSTRAINT` nombra el constraint a propósito: un `DO NOTHING` sin destino también ocultaría un choque de PK, que sería un error real. Si llegan dos peticiones con la misma clave a la vez, la segunda espera en el índice único a que la primera termine, y después ve la fila confirmada (en `READ COMMITTED`, cada sentencia toma una foto nueva).

## Consecuencias

- Positivas: aislamiento entre tenants impuesto por FK; idempotencia y fan-out atómicos; historial completo de intentos, incluidos los abandonados.
- Negativas: `deliveries` y `delivery_attempts` crecen sin límite hasta que se defina la retención; claves compuestas más anchas; generación de UUIDv7 a cargo de la aplicación.
- A partir de ahora: toda consulta de la API filtra por `tenant_id`, y los tests de cada endpoint incluyen acceso cruzado entre tenants (ADR 0005).

## Preguntas abiertas

1. Retención de eventos, entregas e intentos. Define también la ventana real de idempotencia (ADR 0003) y si hará falta particionar `delivery_attempts` por fecha.
2. ¿Hacen falta suscripciones comodín (por ejemplo `invoice.*`)? El modelo actual solo admite coincidencia exacta.
3. ¿Hace falta un catálogo de tipos de evento por tenant, con esquema del payload? Hoy el tipo es texto libre validado por formato.
