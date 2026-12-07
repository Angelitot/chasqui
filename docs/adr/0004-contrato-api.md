# ADR 0004: Contrato de la API v1

- **Estado**: Aceptado
- **Fecha**: 2026-12-07

## Contexto

La API pública es el contrato con los clientes y cambiarla después cuesta caro. Este ADR fija endpoints, formatos, errores, paginación y versionado. Las reglas de idempotencia vienen del ADR 0003, y la autenticación y la seguridad del ADR 0005.

## Decisiones

### D1. Versión en la ruta (`/v1`)

- **A. Prefijo de ruta (recomendada).** Es visible en logs, en la documentación y en `curl`, y es trivial de enrutar. Ya aparece en el requisito (`POST /v1/events`). Costo: una versión nueva duplica rutas.
- **B. Versión por header o media type** (`Accept: application/vnd.chasqui.v1+json`). URLs estables. Costos: es invisible en logs y enlaces, más difícil de probar a mano, y obliga a negociar contenido.

**Reglas:** agregar endpoints, campos de respuesta, parámetros opcionales o códigos de error nuevos es compatible y no cambia la versión; el cliente debe ignorar los campos que no conoce. Quitar o renombrar campos, cambiar tipos o significados, o volver obligatorio algo opcional exige `/v2`. La versión anterior se mantiene durante un periodo anunciado con el header `Sunset` (RFC 8594).

### D2. Paginación por cursor opaco sobre `id`

- **A. Cursor opaco que codifica el último `id` visto (recomendada).** Con UUIDv7, `ORDER BY id` sigue el orden de creación y usa el índice de la PK `(tenant_id, id)`. El costo no crece con la página, y no salta ni repite filas cuando se insertan otras. Al ser opaco (base64url), el orden puede cambiar sin romper clientes. Costo: no permite saltar a la página N.
- **B. `offset` y `limit`.** Es familiar. Costos: el costo crece con el offset, y salta o repite filas si cambian los datos entre páginas.

**Uso:** `?limit=` de 1 a 100 (por omisión 20) y `?cursor=` con el valor de `next_cursor` de la respuesta anterior, repitiendo los mismos filtros. La respuesta es `{"data": [...], "next_cursor": "..."}`, y `next_cursor` vale `null` al final. Los listados van del más nuevo al más viejo, salvo los intentos, que van por `attempt_number` ascendente. Un cursor inválido responde `400`. **No sirve para sincronizar incrementalmente:** dos instancias pueden generar ids que no siguen exactamente el orden de commit.

### D3. Errores en `application/problem+json` (RFC 9457) con código estable

- **A. `type` como URI absoluta por tipo de problema, que apunta al catálogo de este ADR, más la extensión `code` (adoptada).** El `type` se puede abrir en el navegador y lleva a la explicación; el `code` es un texto corto y estable para el código del cliente. Costo: atar `type` a una URL de GitHub; moverlo después es un cambio incompatible.
- **B. `type: "about:blank"` y solo `code`.** No depende de ninguna URL. Costo: RFC 9457 reserva `about:blank` para problemas sin semántica más allá del código HTTP, así que se pierde la referencia a la documentación.

```json
{
  "type": "https://github.com/Angelitot/chasqui/blob/main/docs/adr/0004-contrato-api.md#idempotency-key-reused",
  "title": "Idempotency-Key reutilizada con otro cuerpo",
  "status": 422,
  "detail": "La clave ya se usó con un cuerpo distinto.",
  "code": "idempotency-key-reused",
  "request_id": "3f1c9a0e-8b0d-4c55-9f43-6a8a2f1d7c21"
}
```

**Formato exacto de `type` (decidido):**

```
https://github.com/Angelitot/chasqui/blob/main/docs/adr/0004-contrato-api.md#<code>
```

`<code>` es el valor del campo `code`, en minúsculas y con guiones, y coincide con un encabezado `###` del catálogo de este ADR. La URL es parte del contrato: no se renombran este archivo, la rama `main` ni los encabezados del catálogo. El cliente la trata como un identificador y la compara como texto. Se puede abrir en el navegador una vez que este ADR está en `main`.

`request_id` es el mismo valor que el header `X-Request-Id` de la respuesta y que el `correlationId` de los logs. Los errores de validación agregan `errors: [{"field": "...", "message": "..."}]`. Los `500` nunca incluyen detalles internos.

### D4. Errores de idempotencia según el borrador IETF del header `Idempotency-Key`

- **A. Códigos distintos por causa (recomendada):** falta la clave → `400`; misma clave con otro cuerpo → `422`; la petición original sigue en curso → `409`. Sigue el borrador del IETF (draft-ietf-httpapi-idempotency-key-header), así que el cliente distingue "corrige tu petición" de "reintenta en un momento".
- **B. `409` para todo conflicto de clave.** Es más simple. Costo: el cliente no puede saber si reintentar sirve.

## Convenciones

- **Autenticación:** `Authorization: Bearer <api key>` en todos los endpoints, salvo los de `/v1/admin/`, que usan la clave de administración (ADR 0005). Sin clave o con una inválida responde `401` con `WWW-Authenticate: Bearer`.
- **Formato:** JSON con campos en `snake_case`. Las peticiones con cuerpo exigen `Content-Type: application/json`, y un campo desconocido en la petición responde `400`.
- **Datos:** fechas en RFC 3339 y UTC con milisegundos (`2026-12-07T10:15:30.123Z`); ids como UUID en texto.
- **Aislamiento:** un recurso de otro tenant responde `404`, igual que uno inexistente, y nunca `403`.
- **Correlación:** toda respuesta lleva `X-Request-Id` (ya implementado).

## Endpoints

| Método y ruta | Qué hace | Éxito | Errores propios |
|---|---|---|---|
| `POST /v1/events` | Acepta un evento `{"type", "data"}` y crea sus entregas. Requiere `Idempotency-Key` | `202` + evento | `400`, `409`, `413`, `415`, `422`, `429` |
| `GET /v1/events` | Lista eventos; filtro `type` | `200` + página | `400` |
| `GET /v1/events/{event_id}` | Evento con `data` y conteo de entregas por estado | `200` | `404` |
| `GET /v1/events/{event_id}/deliveries` | Entregas de un evento | `200` + página | `404` |
| `POST /v1/webhook-endpoints` | Crea un endpoint `{"url", "event_types", "description"}`. Devuelve el secreto de firma una sola vez | `201` | `400`, `409` |
| `GET /v1/webhook-endpoints` | Lista los endpoints (sin secretos) | `200` + página | `400` |
| `GET /v1/webhook-endpoints/{endpoint_id}` | Detalle de un endpoint | `200` | `404` |
| `PATCH /v1/webhook-endpoints/{endpoint_id}` | Cambia `url`, `description`, `event_types` (reemplaza el conjunto) o `status` (`enabled`/`disabled`). Al deshabilitar, sus entregas vivas pasan a `dead` | `200` | `400`, `404` |
| `DELETE /v1/webhook-endpoints/{endpoint_id}` | Elimina el endpoint; sus entregas vivas pasan a `canceled` | `204` | `404` |
| `POST /v1/webhook-endpoints/{endpoint_id}/secret/rotate` | Genera un secreto nuevo; el anterior sigue firmando 24 h | `200` + secreto | `404` |
| `GET /v1/deliveries` | Lista entregas; filtros `status` y `endpoint_id`. `status=dead` es la cola de fallidos | `200` + página | `400` |
| `GET /v1/deliveries/{delivery_id}` | Estado, intentos hechos y próximo intento | `200` | `404` |
| `GET /v1/deliveries/{delivery_id}/attempts` | Historial de intentos | `200` + página | `404` |
| `POST /v1/deliveries/{delivery_id}/replay` | Devuelve una entrega `dead` a la cola con presupuesto nuevo | `202` + entrega | `404`, `409` |
| `POST /v1/deliveries/replay` | Reprocesa en lote las `dead` de un endpoint `{"endpoint_id", "dead_since"?, "dead_until"?}` | `202` + `{"replayed": n}` | `400`, `404` |
| `POST /v1/api-keys` | Crea una API key `{"name", "expires_at"?}`. Devuelve la clave una sola vez | `201` | `400`, `409` |
| `GET /v1/api-keys` | Lista claves con `key_hint`, fechas y estado | `200` + página | `400` |
| `DELETE /v1/api-keys/{api_key_id}` | Revoca una clave de inmediato | `204` | `404` |
| `POST /v1/admin/tenants` | **Administración.** Crea un tenant `{"name"}` y su primera API key. Devuelve la clave una sola vez | `201` | `400`, `401`, `404`, `413`, `415` |
| `POST /v1/admin/tenants/{tenant_id}/api-keys` | **Administración.** Emite otra API key `{"name"}` para un tenant existente. Devuelve la clave una sola vez (añadido el 2026-12-07, ver Enmiendas) | `201` | `400`, `401`, `404`, `409`, `413`, `415` |

Todos los endpoints de tenant pueden responder además `401`, `403` (tenant suspendido), `429`, `500` y `503`. El de administración puede responder además `500` y `503`.

Respuesta de `POST /v1/admin/tenants`:

```json
{
  "tenant": {"id": "<uuid>", "name": "Acme", "status": "active", "created_at": "2026-12-07T10:15:30.123Z"},
  "api_key": {"id": "<uuid>", "name": "inicial", "key": "chq_...", "key_hint": "chq_AbCd", "created_at": "2026-12-07T10:15:30.123Z"}
}
```

El tenant y la clave se crean en una sola transacción. La primera clave se llama `inicial` y no vence. El endpoint no es idempotente: repetir la petición crea otro tenant. Si `CHASQUI_ADMIN_KEY` no está definida, responde `404` (`not-found`).

**Alta de tenants (decidido):** por un endpoint de administración, `POST /v1/admin/tenants`, que devuelve la primera API key una sola vez. Se autentica con la clave de la variable `CHASQUI_ADMIN_KEY` y no con una API key de tenant (ADR 0005).

## Catálogo de errores

Cada `code` tiene aquí su encabezado, que es el destino del `type`.

### invalid-request
`400`. JSON mal formado, campo faltante, inválido o desconocido, o cursor inválido. Incluye `errors`.

### idempotency-key-missing
`400`. `POST /v1/events` sin el header `Idempotency-Key`.

### idempotency-key-invalid
`400`. La clave no tiene entre 1 y 255 caracteres ASCII visibles.

### idempotency-key-reused
`422`. La clave ya se usó en este tenant con un cuerpo distinto. Use otra clave para otro evento.

### idempotency-key-in-use
`409`. Hay otra petición en curso con la misma clave. Reintente tras `Retry-After`.

### webhook-url-not-allowed
`400`. La URL no cumple la política: esquema distinto de `https`, credenciales en la URL, fragmento, puerto no permitido o IP literal de una red privada o reservada (ADR 0005).

### unauthenticated
`401`. La API key falta, no existe, está revocada o vencida; o, en `/v1/admin/`, la clave de administración falta o no coincide. La respuesta no dice cuál de esos casos es.

### tenant-suspended
`403`. El tenant está suspendido.

### not-found
`404`. El recurso no existe o pertenece a otro tenant, o los endpoints de administración están deshabilitados.

### delivery-not-replayable
`409`. Solo se reprocesan entregas en estado `dead`.

### limit-reached
`409`. Se alcanzó un límite del tenant (endpoints, tipos por endpoint o API keys activas).

### payload-too-large
`413`. El cuerpo supera el límite (ADR 0003).

### unsupported-media-type
`415`. El cuerpo no es `application/json`.

### rate-limited
`429`. Se superó el límite de eventos por segundo de la API key. Reintente tras `Retry-After`.

### method-not-allowed
`405`. La ruta existe pero no admite ese método (añadido el 2026-12-07, ver Enmiendas).

### internal-error
`500`. Error inesperado. Use `request_id` para reportarlo.

### service-unavailable
`503`. La base de datos no está disponible. Reintente tras `Retry-After`.

## Enmiendas

Cambios al contrato hechos al implementarlo, antes de que haya clientes (2026-12-07):

1. **`POST /v1/admin/tenants/{tenant_id}/api-keys`.** Sin él, un tenant que perdiera su única clave no tendría cómo recuperar el acceso mientras no exista `POST /v1/api-keys`. Respeta el máximo de 5 claves activas (`409 limit-reached`) y responde `404` si el tenant no existe. Cuando se implemente `POST /v1/api-keys`, este endpoint seguirá siendo el camino de recuperación.
2. **Código `method-not-allowed` (405).** Los errores del framework (método no permitido, ruta inexistente, tipo de contenido) salen también como `problem+json`, así que necesitaban código.
3. **Representación del evento.** `POST /v1/events` y los elementos de `GET /v1/events` devuelven `{"id", "type", "created_at"}`. `GET /v1/events/{event_id}` suma `data` y `deliveries`, con el conteo por estado (`pending`, `in_flight`, `succeeded`, `dead`, `canceled`; los estados sin entregas valen `0`). La respuesta de `POST` incluye `Location: /v1/events/{id}`.
4. **`idempotency-key-in-use` (409) aún no se emite.** Con una sola transacción, la segunda petición simultánea espera en el índice único y después ve la fila confirmada, así que recibe la respuesta repetida. El código sigue reservado para si se agrega un tiempo máximo de espera.
5. **Un id de ruta que no es un UUID responde `404`**, igual que uno inexistente.

## Consecuencias

- El contrato se puede probar entero por HTTP con el PostgreSQL embebido, como pide `CLAUDE.md`.
- Cada endpoint necesita tests de acceso cruzado entre tenants y de cada error propio.
- Cuando se implemente, este catálogo pasa a ser contrato público: cambiar un `code` o un `type` exige versión nueva.

## Preguntas abiertas

1. ¿Cuántas entregas como máximo reprocesa `POST /v1/deliveries/replay` por llamada, y cómo se informa si quedan más?
2. ¿Hace falta un mecanismo de versión para el sobre del webhook, independiente de `/v1`?
3. ¿Se publica una especificación OpenAPI generada desde el código? Sería otro archivo de documentación y requiere OK.
