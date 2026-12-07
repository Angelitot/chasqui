# ADR 0003: Semántica de entrega

- **Estado**: Propuesto
- **Fecha**: 2026-12-07

## Contexto

Un cliente envía eventos con `POST /v1/events` y el header `Idempotency-Key`. Chasqui debe entregarlos al menos una vez a cada endpoint suscrito a su tipo, con reintentos de espera creciente, historial de intentos y una cola de fallidos que se reprocesa por API. Este ADR fija qué se promete y qué no. El modelo de datos está en el ADR 0002, y la toma de trabajos y la recuperación ante fallos en el ADR 0006.

## Garantía

**Chasqui garantiza:**

1. Si `POST /v1/events` responde `202`, el evento está confirmado en PostgreSQL junto con una entrega por cada endpoint que, en ese momento, estaba habilitado y suscrito a su tipo.
2. Cada entrega se intenta hasta recibir un `2xx` o hasta agotar la política de reintentos. Si se agota, queda en estado `dead` (cola de fallidos).
3. Cada intento queda registrado con su resultado, incluidos los que un worker caído dejó sin terminar (`lease_expired`).
4. Una entrega `dead` puede volver a la cola por API, con un presupuesto de reintentos nuevo.
5. Reenviar la misma petición con la misma `Idempotency-Key` no crea otro evento mientras el original exista (mínimo 24 h).

**Chasqui no garantiza:**

- **Entrega exactamente una vez.** Puede haber duplicados si un worker cae después de enviar y antes de guardar el resultado, si un worker lento sigue enviando después de vencido su lease, si el receptor procesó la petición pero respondió error o se agotó el tiempo, o si se reprocesa algo que el receptor ya había procesado. El receptor deduplica con el header `webhook-id`, que es el id del evento y no cambia entre intentos (ADR 0005).
- **Orden.** Ni entre eventos ni entre las entregas a un mismo endpoint: hay workers en paralelo y los reintentos reordenan.
- **Entrega a suscripciones posteriores.** Un endpoint creado o suscrito después de aceptado el evento no lo recibe. Un evento sin suscriptores se guarda con cero entregas.
- **Entrega si el receptor no se recupera** dentro de la ventana de reintentos. La entrega queda en `dead` hasta que alguien la reprocese.
- **Durabilidad mayor que la de PostgreSQL.** Backups y réplicas son materia del RUNBOOK.
- **Latencia máxima.** No hay mediciones todavía; el primer intento depende del intervalo de sondeo de los workers (ADR 0006).

## Decisiones

### D1. Fan-out síncrono al aceptar el evento

- **A. Crear las entregas en la misma transacción que el evento (recomendada).** Es atómico: o se guarda el evento con todas sus entregas o nada. Las suscripciones que valen son las del instante de aceptación, una regla fácil de explicar. Costos: la petición tarda más cuantos más endpoints coincidan, y por eso hay un límite de endpoints por tenant.
- **B. Guardar el evento y repartirlo después** con un despachador asíncrono. La ingesta es más rápida. Costos: el evento necesita estados propios (`pendiente de reparto`), aparece un worker más, y la regla de qué suscripciones aplican se vuelve ambigua.

### D2. Ventana de idempotencia atada a la vida del evento

- **A. `UNIQUE (tenant_id, idempotency_key)` en `events` (recomendada).** La clave se recuerda mientras exista el evento; el contrato promete un mínimo de 24 h y la duración real depende de la retención (pregunta abierta). Basta un solo `INSERT ... ON CONFLICT`. Costo: la clave no puede reutilizarse para otro evento mientras el original exista.
- **B. Tabla `idempotency_keys` con vencimiento** y purga periódica. La ventana es independiente de la retención. Costos: dos inserciones, un job de purga y otro estado que mantener consistente.

**Alcance:** tenant y clave. Dos tenants pueden usar la misma clave. Todas las API keys de un tenant comparten el mismo espacio.

**Formato:** de 1 a 255 caracteres ASCII visibles (`0x21` a `0x7E`). El header es obligatorio: si falta, responde `400`.

### D3. La huella de la petición es el hash de los bytes recibidos

- **A. SHA-256 del cuerpo HTTP tal como llegó (recomendada).** Es simple, determinista y no depende del parser. Un reintento legítimo reenvía los mismos bytes. Costo: un JSON equivalente con otro formato (espacios, orden de claves) cuenta como cuerpo distinto y recibe `422`. Es el fallo seguro: mejor rechazar que aceptar en silencio algo diferente.
- **B. SHA-256 del JSON canónico** (RFC 8785). Tolera diferencias de formato. Costos: hay que implementar la canonicalización, y un error en ella provocaría falsos "iguales".

**Resultado según la clave:**

| Caso | Respuesta |
|---|---|
| Clave nueva | `202` con el evento creado |
| Clave existente y mismo hash | `202` con el mismo cuerpo que la primera vez y el header `Idempotency-Replayed: true` |
| Clave existente y hash distinto | `422`, problema `idempotency-key-reused` (ADR 0004) |
| La petición original con esa clave sigue en curso | La segunda espera en el índice único; si supera `lock_timeout`, responde `409` (`idempotency-key-in-use`) con `Retry-After` |

La respuesta repetida se arma solo con campos inmutables del evento (`id`, `type`, `created_at`), para que sea idéntica a la original sin tener que guardarla.

### D4. Espera exponencial con jitter acotado

- **A. `espera = min(tope, base × 2^(n-1)) × U(0,8; 1,2)` (recomendada).** Dispersa los reintentos para que no lleguen todos juntos a un receptor que vuelve, y la ventana total sigue siendo predecible y documentable. Costo: dispersa menos que el jitter completo cuando muchas entregas fallan al mismo tiempo.
- **B. Jitter completo: `U(0, min(tope, base × 2^(n-1)))`.** Es el que más dispersa. Costo: la ventana total es muy variable, y una espera puede ser casi cero.

### D5. Los 4xx son fallos permanentes, salvo 408 y 429

- **A. Clasificar por código (recomendada).** Un 4xx significa que el receptor rechazó esta petición tal como es, y reenviar los mismos bytes normalmente produce la misma respuesta. Fallar pronto ahorra carga al receptor y avisa antes. Costo: un error transitorio del receptor que responde 4xx (un 404 durante un despliegue, un 401 mientras rota su secreto) manda la entrega a `dead` y obliga a reprocesarla por API.
- **B. Reintentar cualquier respuesta que no sea 2xx.** Es más tolerante con receptores mal configurados por un rato. Costo: gasta los reintentos de toda la ventana contra un endpoint que siempre va a rechazar.

Queda como pregunta abierta confirmar A, porque afecta lo que percibe el cliente.

## Política de reintentos (propuesta, configurable)

Base 30 s, factor 2, tope 6 h, jitter ±20 %, **14 intentos** en total (el inicial y 13 reintentos) por ciclo.

| Intento | Espera nominal antes del intento | Acumulado nominal |
|---|---|---|
| 1 | Ninguna; se envía cuando un worker la toma | 0 |
| 2 a 6 | 30 s, 1 min, 2 min, 4 min, 8 min | 15 min 30 s |
| 7 a 11 | 16 min, 32 min, 1 h 4 min, 2 h 8 min, 4 h 16 min | 8 h 31 min 30 s |
| 12 a 14 | 6 h cada uno (tope) | 26 h 31 min 30 s |

Con el jitter, la ventana total queda entre unas 21 h 13 min y 31 h 50 min. Si la respuesta es `429` o `503` con `Retry-After` válido, la espera es el mayor entre el calculado y `Retry-After`, sin pasar del tope. Un intento cuyo lease vence cuenta dentro del presupuesto: así una entrega que tumba al worker termina en `dead` en lugar de repetirse para siempre.

| Resultado del intento | Clasificación |
|---|---|
| `2xx` | Éxito |
| `408`, `429`, `5xx` | Reintentable |
| Timeout, conexión rechazada o cortada, error de DNS, error de TLS | Reintentable |
| `3xx` | Permanente: no se siguen redirecciones (ADR 0005) |
| Cualquier otro `4xx` | Permanente (D5) |
| Destino bloqueado por la regla anti-SSRF | Permanente |

## Mensaje entregado

`POST` a la URL del endpoint, con `Content-Type: application/json`, las cabeceras de firma del ADR 0005 y este cuerpo:

```json
{"id": "<uuid del evento>", "type": "invoice.paid", "timestamp": "2026-12-07T10:15:30.123Z", "data": { }}
```

`timestamp` es el `created_at` del evento, en UTC y RFC 3339. `data` es el objeto que envió el cliente, tal como lo guarda `jsonb` (D5 del ADR 0002).

## Timeouts y límites (propuestos, configurables)

Ninguno de estos valores sale de una medición. Son límites de protección con su motivo, y se revisarán al medir.

| Parámetro | Propuesta | Motivo |
|---|---|---|
| Conexión al receptor (TCP y TLS) | 5 s | Un receptor que no acepta conexiones no debe ocupar un worker |
| Tiempo total por intento, límite duro | 15 s | El receptor debe responder rápido y procesar después; acota los workers ocupados |
| Cuerpo de respuesta leído | 1 KiB | Solo para diagnóstico en el historial; protege contra respuestas enormes |
| Lease de una entrega en curso | 60 s | Debe superar el tiempo total más el margen para guardar el resultado (ADR 0006) |
| Cuerpo de `POST /v1/events` | 256 KiB | Acota la memoria por entrega en curso y el tamaño de fila |
| Eventos por segundo por API key | Sin valor todavía | Se fija tras medir; ver preguntas abiertas |
| Endpoints activos por tenant | 20 | Acota el fan-out de la transacción de ingesta |
| Tipos suscritos por endpoint | 50 | Acota el tamaño de la suscripción |

## Consecuencias

- El receptor debe ser idempotente y deduplicar por `webhook-id`. Se documenta en el contrato (ADR 0004).
- La cola de fallidos es parte normal del producto, no una anomalía: necesita métricas y un listado por API.
- Cambiar la política no afecta a las entregas ya programadas hasta su próximo intento.

## Preguntas abiertas

1. ¿Qué ventana total de reintentos necesita el cliente objetivo? La propuesta da unas 26 h nominales.
2. Confirmar D5: ¿4xx como fallo permanente?
3. Valor del límite de eventos por segundo por API key, y si debe ser global con más de una instancia (ADR 0005).
4. Retención de eventos, que fija la ventana real de idempotencia por encima de las 24 h mínimas.
5. ¿Deshabilitar automáticamente un endpoint que acumula fallos durante días, con aviso al tenant?
