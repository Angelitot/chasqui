# Arquitectura de Chasqui

> **Estado:** diseño aprobado el 2026-12-07, pendiente de implementar. Lo implementado hoy es el esqueleto: arranque, Flyway con la migración V1 vacía, Actuator, logs JSON y `correlationId`. Nada de lo descrito aquí sobre eventos, webhooks o entregas existe todavía en el código.

## Qué hace

Chasqui recibe eventos de sus clientes (tenants) por una API HTTP, los guarda y los entrega por HTTP a las URLs de webhook que cada tenant suscribió por tipo de evento. Promete entrega al menos una vez, con reintentos de espera creciente, historial de cada intento y una cola de fallidos que se reprocesa por API.

**No hace**, por diseño:
- entrega exactamente una vez;
- orden garantizado;
- transformación de payloads;
- interfaz web;
- entrega a suscripciones creadas después del evento.

Ver el ADR 0003.

## Componentes

```mermaid
flowchart LR
    cliente[Cliente del tenant] -->|HTTPS + API key| api[API REST /v1]
    api -->|evento y entregas en una transacción| db[(PostgreSQL 17)]
    workers[Pool de workers] -->|reclama con SKIP LOCKED y guarda resultados| db
    workers -->|POST firmado| receptor[Endpoints de webhook]
    prometheus[Prometheus] -->|scrape| actuator[Actuator, puerto de gestión]
```

PostgreSQL es la única pieza con estado: guarda los datos, hace de cola de trabajo y es el reloj de referencia. No hay broker ni cache.

### Un proceso con dos roles

- **A. Un solo despliegue Spring Boot con API y workers, cada rol activable por configuración (recomendada).** Una imagen, un pipeline y un conjunto de tests. Si hace falta, se escalan por separado desplegando la misma imagen con roles distintos. Costo: el código de ambos roles convive en un proceso, y un fallo de memoria de uno afecta al otro si corren juntos.
- **B. Dos servicios (API y worker).** Aislamiento total. Costos: dos despliegues, contratos internos y más infraestructura para un proyecto de 8 semanas.

## Paquetes

| Paquete | Responsabilidad |
|---|---|
| `tenants` | Tenants, alta por `/v1/admin/tenants`, API keys, autenticación `Bearer` y límite de peticiones |
| `events` | `POST /v1/events`, idempotencia, fan-out a entregas y consulta de eventos |
| `webhooks` | Endpoints, suscripciones por tipo, secretos de firma cifrados y política de URLs |
| `deliveries` | Cola, ciclo del worker, firma, cliente HTTP con protección anti-SSRF, reintentos, cola de fallidos y reprocesamiento |
| `observability` | `correlationId` (ya existe) y métricas de dominio |

`events` usa `webhooks` para resolver suscriptores y `deliveries` para crear entregas. `deliveries` usa `webhooks` para leer la URL y los secretos. Ninguno depende de `events` salvo para leer el payload.

## Flujo de un evento

```mermaid
sequenceDiagram
    participant C as Cliente
    participant A as API
    participant DB as PostgreSQL
    participant W as Worker
    participant R as Receptor
    C->>A: POST /v1/events con Idempotency-Key
    A->>DB: INSERT evento ON CONFLICT DO NOTHING e INSERT entregas, en una transacción
    A-->>C: 202 con el evento, o la respuesta repetida
    loop cada intervalo de sondeo
        W->>DB: reclamar entregas disponibles, con lease
    end
    W->>R: POST firmado con webhook-id, webhook-timestamp y webhook-signature
    R-->>W: 2xx, error o timeout
    W->>DB: guardar el intento y el nuevo estado, con fencing
```

Detalle de cada paso:
- idempotencia y fan-out: ADR 0002 y ADR 0003;
- reclamo, lease y fencing: ADR 0006;
- firma y SSRF: ADR 0005.

## Estados de una entrega

```mermaid
stateDiagram-v2
    [*] --> pending: evento aceptado
    pending --> in_flight: un worker la reclama
    in_flight --> succeeded: respuesta 2xx
    in_flight --> pending: fallo reintentable
    in_flight --> in_flight: lease vencido, la reclama otro worker
    in_flight --> dead: fallo permanente, sin presupuesto o endpoint deshabilitado
    pending --> dead: endpoint deshabilitado
    pending --> canceled: endpoint eliminado
    in_flight --> canceled: endpoint eliminado
    dead --> pending: reprocesar por API
    dead --> succeeded: éxito tardío de un worker lento
    pending --> succeeded: éxito tardío de un worker lento
    succeeded --> [*]
    canceled --> [*]
```

El evento no tiene estado propio. Su progreso se calcula desde sus entregas (ADR 0002).

## Observabilidad

- Logs JSON con `correlationId` en cada petición (ya implementado). En los logs de los workers, el `correlationId` es el id de la entrega.
- Métricas Micrometer propuestas:
  - `chasqui.events.received` (por resultado: creado, repetido, rechazado);
  - `chasqui.deliveries.claimable` (backlog);
  - `chasqui.delivery.attempts` (por resultado, ya implementada);
  - `chasqui.delivery.attempt.duration` (ya implementada);
  - `chasqui.deliveries.dead`;
  - `chasqui.delivery.results.fenced` (resultados descartados por fencing, ya implementada);
  - `chasqui.deliveries.claimed` y `chasqui.deliveries.swept` (reclamadas y barridas a `dead`, ya implementadas).
- Actuator está en un puerto de gestión (8081) que no se publica; el puerto público solo ofrece `/healthz` (ADR 0005, ya implementado).

## Configuración

Solo por variables de entorno (`CLAUDE.md`):
- **existentes:** `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `CHASQUI_ADMIN_KEY` (ADR 0005), los de workers (`CHASQUI_WORKER_*`, incluidos los reintentos del ADR 0003), conexiones e hilos, con valores livianos por omisión (ADR 0006);
- **previstas:** `CHASQUI_SECRETS_KEY` (ADR 0005) y los timeouts y límites del envío HTTP (ADR 0003).

Los workers están desactivados por omisión (`CHASQUI_WORKER_ENABLED=false`) hasta que exista el cliente HTTP real: la entrega es un puerto (`DeliverySender`) y, si se activan sin una implementación, la aplicación no arranca.

## Decisiones

| ADR | Título | Estado |
|---|---|---|
| [0001](adr/0001-base-de-datos.md) | PostgreSQL como único motor en todos los entornos | Aceptado |
| [0002](adr/0002-modelo-de-datos.md) | Modelo de datos | Aceptado |
| [0003](adr/0003-semantica-de-entrega.md) | Semántica de entrega | Aceptado |
| [0004](adr/0004-contrato-api.md) | Contrato de la API v1 | Aceptado |
| [0005](adr/0005-seguridad-y-amenazas.md) | Modelo de amenazas y decisiones de seguridad | Aceptado |
| [0006](adr/0006-concurrencia-y-recuperacion.md) | Toma de trabajos, concurrencia y recuperación | Aceptado |
| [0007](adr/0007-postgresql-como-cola.md) | PostgreSQL como cola de entregas, con mediciones | Aceptado |

## Decididas

Aprobadas el 2026-12-07. Eran las que bloqueaban la implementación.

1. **Alta de tenants:** `POST /v1/admin/tenants`, protegido por `CHASQUI_ADMIN_KEY` y deshabilitado si la variable no está definida. Devuelve la primera API key una sola vez (ADR 0004 y ADR 0005).
2. **UUIDv7:** librería `java-uuid-generator` 5.2.0, con su generador de bits aleatorios por id (ADR 0002).
3. **Cliente HTTP saliente:** Apache HttpClient 5 con resolver DNS por instancia (ADR 0005).
4. **4xx:** fallo permanente, salvo 408 y 429 (ADR 0003, D5).
5. **`type` de los errores:** URL bajo `https://github.com/Angelitot/chasqui` que apunta al catálogo del ADR 0004.

Además, como restricción general, los valores por defecto son livianos para equipos de pocos recursos y todos son configurables (ADR 0006).

## Preguntas pendientes

No bloquean la implementación. Se construye con el valor provisional hasta que se decida otra cosa.

| N.º | Pregunta | Valor provisional | ADR |
|---|---|---|---|
| 6 | Retención de eventos, entregas e intentos | Sin purga; la idempotencia dura lo que dure el evento (mínimo prometido: 24 h) | 0002, 0003 |
| 7 | Ventana total de reintentos | 14 intentos, unas 26 h nominales | 0003 |
| 8 | Límite de eventos por segundo por API key, y si es global | Sin límite activo hasta medir; en memoria y por instancia | 0003, 0005 |
| 9 | Suscripciones comodín y catálogo de tipos | Coincidencia exacta, sin catálogo | 0002 |
| 10 | Tope del reprocesamiento en lote | 100 por llamada; el cliente repite mientras `replayed` sea 100 | 0004 |
| 11 | Versión del sobre del webhook y OpenAPI | Sin versión propia ni especificación publicada | 0004 |
| 12 | RLS como segunda capa de aislamiento | Sin RLS | 0005 |
| 13 | Verificación de URLs, puertos y concurrencia por host | Sin verificación; solo 443; 2 envíos simultáneos por host | 0005 |
| 14 | Secreto de firma consultable | No: solo al crear y rotar | 0005 |
| 15 | Deshabilitado automático y circuit breaker | Ninguno de los dos | 0003, 0006 |
| 16 | Reparto equitativo entre tenants | Sin reparto; orden global por `available_at` | 0006 |
| 17 | Modelo de hilos de los workers | Pool fijo de hilos de plataforma (`CHASQUI_WORKER_CONCURRENCY`, 4 por omisión), ya implementado; se revisa al medir con receptores reales | 0006 |

## Antes de implementar

El diseño de los ADR 0002 a 0006 está aprobado. Las migraciones V2 a V5 se crean tal como están en el ADR 0002; ninguna de las decisiones anteriores exige cambiar su SQL. Una vez publicadas, son inmutables.
