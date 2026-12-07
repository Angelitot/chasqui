# Arquitectura de Chasqui

> **Estado:** diseño propuesto, pendiente de aprobación. Lo implementado hoy es el esqueleto: arranque, Flyway con la migración V1 vacía, Actuator, logs JSON y `correlationId`. Nada de lo descrito aquí sobre eventos, webhooks o entregas existe todavía en el código.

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
| `tenants` | Tenants, API keys, autenticación `Bearer` y límite de peticiones |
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
  - `chasqui.delivery.attempts` (por resultado);
  - `chasqui.delivery.attempt.duration`;
  - `chasqui.deliveries.dead`;
  - `chasqui.delivery.results.fenced` (resultados descartados por fencing).
- Actuator pasa a un puerto de gestión no publicado (ADR 0005).

## Configuración

Solo por variables de entorno (`CLAUDE.md`):
- **existentes:** `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` y `SPRING_DATASOURCE_PASSWORD`;
- **previstas:** `CHASQUI_SECRETS_KEY` (ADR 0005) y los parámetros de reintentos, timeouts y límites (ADR 0003), con los valores propuestos por omisión.

## Decisiones

| ADR | Título | Estado |
|---|---|---|
| [0001](adr/0001-base-de-datos.md) | PostgreSQL como único motor en todos los entornos | Aceptado |
| [0002](adr/0002-modelo-de-datos.md) | Modelo de datos | Propuesto |
| [0003](adr/0003-semantica-de-entrega.md) | Semántica de entrega | Propuesto |
| [0004](adr/0004-contrato-api.md) | Contrato de la API v1 | Propuesto |
| [0005](adr/0005-seguridad-y-amenazas.md) | Modelo de amenazas y decisiones de seguridad | Propuesto |
| [0006](adr/0006-concurrencia-y-recuperacion.md) | Toma de trabajos, concurrencia y recuperación | Propuesto |

## Preguntas abiertas

Consolidadas desde los ADR. Las primeras bloquean la implementación; las demás pueden decidirse después.

**Bloquean el inicio de la implementación:**

1. **Alta de tenants** y de su primera API key: endpoint de administración, comando o SQL en el RUNBOOK (ADR 0004).
2. **Generación de UUIDv7:** implementación propia con tests o librería (ADR 0002).
3. **Cliente HTTP saliente** con resolver DNS por instancia para fijar la IP, por ejemplo Apache HttpClient 5. Es una dependencia nueva (ADR 0005).
4. **4xx como fallo permanente**, salvo 408 y 429 (ADR 0003, D5).
5. **URI de `type` en los errores:** GitHub o un dominio propio. Cambiarla después rompe el contrato (ADR 0004).

**Pueden decidirse después, con valores provisionales:**

6. Retención de eventos, entregas e intentos, que también fija la ventana real de idempotencia (ADR 0002 y ADR 0003).
7. Ventana total de reintentos; se proponen unas 26 h nominales (ADR 0003).
8. Valor del límite de eventos por segundo por API key, y si debe ser global con varias instancias (ADR 0003 y ADR 0005).
9. Suscripciones comodín y catálogo de tipos de evento (ADR 0002).
10. Tope del reprocesamiento en lote (ADR 0004).
11. Versión del sobre del webhook y especificación OpenAPI (ADR 0004).
12. RLS como segunda capa de aislamiento (ADR 0005).
13. Verificación de la propiedad de las URLs, puertos permitidos y concurrencia por host de destino (ADR 0005).
14. Secreto de firma consultable o solo al crear y rotar (ADR 0005).
15. Deshabilitar automáticamente los endpoints con fallos prolongados, y circuit breaker por endpoint (ADR 0003 y ADR 0006).
16. Reparto equitativo entre tenants en el reclamo (ADR 0006).
17. Modelo de hilos de los workers (ADR 0006).

## Antes de implementar

Ningún ADR propuesto se implementa sin el OK explícito del responsable del proyecto. Cuando haya OK, cada ADR pasa a "Aceptado" con las respuestas a sus preguntas abiertas, y las migraciones V2 a V5 se crean tal como quedaron aprobadas: después de publicadas, son inmutables.
