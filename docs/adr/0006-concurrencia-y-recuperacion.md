# ADR 0006: Toma de trabajos, concurrencia y recuperación ante fallos

- **Estado**: Aceptado
- **Fecha**: 2026-12-07

## Contexto

Un pool de workers, en una o varias instancias, toma entregas desde PostgreSQL con `FOR UPDATE SKIP LOCKED`, hace la petición HTTP y guarda el resultado. Un worker puede morir, quedarse colgado o perder la base en cualquier punto. La garantía es al menos una vez (ADR 0003): no se puede perder una entrega, y los duplicados se aceptan solo cuando son inevitables. Las tablas están en el ADR 0002.

## Decisiones

### D1. Lease con vencimiento y fencing, sin transacción abierta durante el HTTP

- **A. Lease (recomendada).** Reclamar es una transacción corta: marca la entrega `in_flight` y pone `available_at = now() + lease`. El HTTP se hace sin transacción, y el resultado se guarda en otra transacción corta. Si el worker desaparece, la fila vuelve a ser reclamable cuando vence el lease. El resultado solo se aplica si `attempt_count` sigue siendo el del reclamo (fencing). Costos: hay que elegir bien la duración del lease, un worker lento puede producir un duplicado, y hay más lógica.
- **B. Bloqueo de fila mantenido durante el HTTP.** Si el worker muere, se cierra su conexión y PostgreSQL libera el bloqueo sin lógica extra, y un worker lento no causa duplicados. Costos: una conexión por entrega en curso, así que el pool de conexiones limita la concurrencia. Las transacciones largas retienen el horizonte de vacuum de toda la base y generan bloat. Si la caída es de red, el servidor puede tardar en notarla. Y reiniciar la base corta todos los envíos.

Se recomienda A porque las conexiones y las transacciones largas son el recurso escaso de PostgreSQL, y la duplicación que agrega ya está permitida por la garantía.

### D2. El intento se cuenta al reclamar

- **A. `attempt_count` y `cycle_attempt_count` suben en el reclamo (recomendada).** Una entrega que tumba al worker (poison) agota su presupuesto y termina en `dead`. El número de intento sirve como token de fencing. El historial muestra los intentos abandonados como `lease_expired`. Costo: una caída del worker gasta un intento de la entrega aunque no se haya enviado nada.
- **B. Contar al guardar el resultado.** Una caída no gasta intentos. Costo: un mensaje poison se reintenta para siempre, salvo con un contador aparte.

### D3. Despertar a los workers por sondeo

- **A. Sondeo cada intervalo configurable, con propuesta de 1 s (recomendada).** Es simple y robusto. Si un reclamo vuelve lleno, se sondea otra vez enseguida. Costo: en reposo, el primer intento puede esperar hasta un intervalo, y hay consultas aunque no haya trabajo (baratas gracias al índice parcial). No hay mediciones de esa latencia todavía.
- **B. `LISTEN/NOTIFY` más sondeo de respaldo.** Menos latencia en reposo. Costos: una conexión dedicada por instancia; las notificaciones se pierden si no hay nadie escuchando, así que el sondeo sigue haciendo falta; hay más piezas.

## Ciclo del worker

**1. Barrido.** Las entregas con lease vencido y sin presupuesto pasan a `dead`:

```sql
WITH exhausted AS (
    UPDATE deliveries
    SET status = 'dead', dead_reason = 'attempts_exhausted', completed_at = now(), updated_at = now()
    WHERE status = 'in_flight' AND available_at <= now() AND cycle_attempt_count >= :max_attempts
    RETURNING tenant_id, id, attempt_count
)
UPDATE delivery_attempts a
SET outcome = 'lease_expired', finished_at = now()
FROM exhausted e
WHERE a.tenant_id = e.tenant_id AND a.delivery_id = e.id
  AND a.attempt_number = e.attempt_count AND a.outcome = 'in_progress';
```

**2. Reclamo.** Se reclaman como máximo tantas entregas como workers libres haya, porque el lease empieza a correr al reclamar:

```sql
WITH claimable AS (
    SELECT tenant_id, id, status
    FROM deliveries
    WHERE status IN ('pending', 'in_flight')
      AND available_at <= now()
      AND cycle_attempt_count < :max_attempts
    ORDER BY available_at
    LIMIT :free_workers
    FOR UPDATE SKIP LOCKED
)
UPDATE deliveries d
SET status = 'in_flight',
    available_at = now() + make_interval(secs => :lease_seconds),
    attempt_count = d.attempt_count + 1,
    cycle_attempt_count = d.cycle_attempt_count + 1,
    last_attempt_at = now(),
    updated_at = now()
FROM claimable c
WHERE d.tenant_id = c.tenant_id AND d.id = c.id
RETURNING d.tenant_id, d.id, d.event_id, d.endpoint_id, d.attempt_count, c.status AS previous_status;
```

En la misma transacción, para cada fila reclamada:
- si `previous_status = 'in_flight'`, se marca `lease_expired` el intento `attempt_count - 1`, cuando sigue `in_progress`;
- se inserta el intento `attempt_count` como `in_progress`.

`c.status` es el valor anterior a la actualización: PostgreSQL 17 no tiene `RETURNING OLD`, que llega en la 18. Si otra transacción cambió la fila antes de bloquearla, `FOR UPDATE` vuelve a evaluar el `WHERE` sobre la versión nueva y la descarta si ya no califica.

**3. Envío, sin transacción.**
1. Se leen el evento, el endpoint y sus secretos vigentes.
2. Si el endpoint ya no está `enabled`, el intento queda `not_sent` y la entrega pasa a `dead` (`endpoint_disabled`) o a `canceled`, con el mismo fencing que un fallo.
3. Si está habilitado, se firma y se envía con la política anti-SSRF del ADR 0005, con un límite duro de 15 s.

**4. Resultado, en una transacción.** Se completa el intento propio:

```sql
UPDATE delivery_attempts
SET outcome = :outcome, finished_at = now(), destination_ip = :ip, response_status = :status,
    response_body_excerpt = :excerpt, error_kind = :error_kind, error_detail = :detail,
    duration_ms = :duration_ms
WHERE tenant_id = :tenant_id AND delivery_id = :delivery_id AND attempt_number = :attempt_number
  AND outcome IN ('in_progress', 'lease_expired');
```

Si el intento fue un éxito, gana siempre, aunque otro worker ya haya reclamado la entrega:

```sql
UPDATE deliveries
SET status = 'succeeded', dead_reason = NULL, completed_at = now(), updated_at = now()
WHERE tenant_id = :tenant_id AND id = :delivery_id AND status IN ('pending', 'in_flight', 'dead');
```

Si fue un fallo, se reprograma o pasa a `dead`, solo si este worker sigue siendo el dueño (fencing):

```sql
UPDATE deliveries
SET status = :next_status,  -- 'pending' (reintento), 'dead' o 'canceled' (endpoint eliminado)
    available_at = now() + make_interval(secs => :delay_seconds),
    dead_reason = :dead_reason,  -- NULL salvo en 'dead'
    completed_at = CASE WHEN :next_status <> 'pending' THEN now() END,
    updated_at = now()
WHERE tenant_id = :tenant_id AND id = :delivery_id
  AND status = 'in_flight' AND attempt_count = :attempt_number;
```

Si el fallo no actualiza ninguna fila, el lease venció y otro worker tiene la entrega, o el endpoint se deshabilitó o eliminó. El resultado queda en el historial y no se hace nada más.

## Recursos y valores por defecto

**Decidido:** Chasqui debe funcionar bien en un equipo de pocos recursos. Los valores por defecto son livianos y todos se pueden cambiar por variables de entorno. No salen de mediciones; se suben solo cuando una medición lo pida.

| Parámetro | Por defecto | Variable de entorno |
|---|---|---|
| Entregas simultáneas por instancia (workers) | 4 | `CHASQUI_WORKER_CONCURRENCY` |
| Intervalo de sondeo (D3) | 1 s | `CHASQUI_WORKER_POLL_INTERVAL` |
| Espera máxima de envíos al apagar | 20 s | `CHASQUI_WORKER_SHUTDOWN_TIMEOUT` |
| Conexiones máximas a PostgreSQL | 5 | `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` |
| Conexiones ociosas mínimas | 1 | `SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE` |
| Hilos HTTP máximos de la API | 20 | `SERVER_TOMCAT_THREADS_MAX` |

El pool de conexiones puede ser casi igual al número de workers, y compartirse con la API, porque ninguna transacción queda abierta durante el HTTP (D1). El cliente HTTP saliente no abre más conexiones que workers haya. El costo es un rendimiento bajo: con 4 workers y receptores que agotan los 15 s, se completan unos 16 intentos por minuto.

## Invariantes

1. **Ninguna transacción queda abierta durante una llamada HTTP.**
2. **El lease es mayor que el tiempo total del intento más un margen para guardar el resultado.** Propuesta: 60 s contra 15 s. La aplicación valida esta relación al arrancar y no arranca si no se cumple.
3. **Solo se usa el reloj de PostgreSQL (`now()`) para leases y reintentos**, así que no hay desfase entre instancias.
4. **Reprogramar o declarar `dead` exige ser el dueño actual del lease.** Un éxito siempre se registra. `canceled` es final.
5. **`attempt_count` solo crece**, y cada intento tiene un número único por entrega.
6. **No se reclama más trabajo que workers libres.** Un trabajo reclamado y esperando en memoria consumiría su lease sin enviarse.

## Escenarios de fallo

| Escenario | Qué pasa | ¿Se pierde? | ¿Se duplica? |
|---|---|---|---|
| El worker muere tras reclamar y antes de enviar | Vence el lease; otro worker la reclama, marca `lease_expired` el intento anterior y envía. El intento abandonado cuenta en el presupuesto | No | No |
| El worker muere tras enviar y antes de guardar | Igual que el anterior; el receptor la recibe dos veces | No | Sí; el receptor deduplica por `webhook-id` |
| Un worker lento (pausa de GC, red) supera su lease | Otro worker la reclama. Cuando el lento termina, su intento queda en el historial, pero su fallo no se aplica; su éxito sí | No | Posible |
| PostgreSQL no responde al guardar el resultado | El worker reintenta guardar con esperas cortas mientras le quede lease; si no puede, el lease vence y la entrega se reintenta | No | Posible |
| La API cae después del commit y antes de responder | El cliente reintenta con la misma `Idempotency-Key` y recibe la respuesta repetida | No | No |
| La API cae antes del commit | La transacción se deshace; el reintento del cliente crea el evento | No | No |
| La entrega tumba al worker cada vez (poison) | Cada reclamo gasta presupuesto; al agotarse, el barrido la pasa a `dead` | No; queda en la cola de fallidos | — |
| Dos workers compiten por la misma fila | `SKIP LOCKED`: uno la toma y el otro la salta; tras el commit, ya no es reclamable hasta que vence el lease | No | No |
| Se deshabilita o elimina un endpoint con envíos en curso | Las entregas vivas pasan a `dead` o `canceled`. El envío en curso termina: su fallo no se aplica y su éxito sí | No | No |
| Dos reprocesamientos simultáneos de la misma entrega | El `UPDATE` exige `status = 'dead'`, así que el segundo no encuentra fila y responde `409` | No | No |
| Apagado ordenado o despliegue | Deja de reclamar y espera los envíos en curso hasta un tope. Lo que quede lo recupera el vencimiento del lease | No | Posible |

## Riesgos que quedan

- **Equidad entre tenants.** `ORDER BY available_at` es global: un tenant con mucho atraso retrasa a los demás.
- **Endpoint caído con muchas entregas.** Cada una reintenta por su cuenta y puede ocupar un worker hasta 15 s. Un circuit breaker por endpoint, que posponga sus entregas tras varios fallos seguidos, lo evitaría.
- **Bloat en `deliveries`.** Cambiar `available_at`, que está indexada, impide las actualizaciones HOT. Hace falta vigilar el tamaño de la tabla y el autovacuum, y ajustar solo con mediciones.
- **Duplicados por leases cortos.** Si el tiempo de guardado real se acerca al margen, aumentan los duplicados. Una métrica de "resultados descartados por fencing" lo hace visible.

## Consecuencias

- Las pruebas de este ADR son de comportamiento contra el PostgreSQL embebido: reclamo concurrente con varios hilos, lease vencido, fencing de un worker lento simulado, poison y barrido.
- Métricas mínimas: entregas reclamables (backlog), intentos por resultado, resultados descartados por fencing, entregas en `dead` y duración de los intentos.

## Preguntas abiertas

1. ¿Hace falta reparto equitativo entre tenants desde el inicio (reclamo por rondas o tope por tenant en cada lote)?
2. ¿Se implementa un circuit breaker por endpoint en v1, y con qué umbrales?
3. ¿Qué modelo de hilos usan los workers: pool fijo de hilos de plataforma o hilos virtuales con un semáforo? Provisionalmente, un pool fijo del tamaño de `CHASQUI_WORKER_CONCURRENCY`; se revisa al medir.
