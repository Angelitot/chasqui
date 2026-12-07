# ADR 0007: PostgreSQL alcanza como cola de entregas

- **Estado**: Aceptado
- **Fecha**: 2026-12-07

## Contexto

El ADR 0006 diseñó la cola de entregas sobre PostgreSQL: reclamo con `FOR UPDATE SKIP LOCKED`, lease, fencing y barrido. Ya está implementada (paquete `deliveries`). Falta saber si PostgreSQL alcanza como cola o si hace falta un broker (Redis o RabbitMQ). La decisión tiene que salir de mediciones, no de estimaciones.

Restricciones: el equipo de desarrollo no puede correr Docker ni más servicios, y el ADR 0003 (D1) crea las entregas en la misma transacción que el evento.

## Cómo se midió

- **Benchmark:** `QueueBenchmark`, excluido de `mvn verify`. Se reproduce con `./mvnw -B test -Dtest=QueueBenchmark -Dsurefire.excludedGroups=ninguno` o con el workflow `Benchmark de la cola` de GitHub Actions.
- **Qué hace cada repetición:**
  - carga N entregas pendientes, una por evento y todas al mismo endpoint;
  - arranca los workers reales (`WorkerPool`, con el SQL del ADR 0006) con un `DeliverySender` falso que responde 200 al instante o tras 50 ms;
  - mide con el reloj de PostgreSQL desde antes de arrancar los workers hasta el último `completed_at`;
  - comprueba que no hubo pérdidas ni duplicados (N entregas `succeeded` y N intentos).
- **Parámetros:** sondeo de 100 ms, lease de 60 s, 3 repeticiones por escenario. Se informa la mediana. Las instancias corren en la misma JVM y comparten un pool de 80 conexiones.
- **Máquina:**
  - runner `ubuntu-latest` de GitHub Actions: 4 vCPU Intel Xeon Platinum 8573C, 15 GiB de RAM;
  - OpenJDK 21.0.13.1 y PostgreSQL 17.12 (binarios embebidos de Zonky), con `shared_buffers` de 128 MB;
  - la aplicación y la base en la misma máquina, sin latencia de red;
  - ejecución del 2026-12-07 sobre el commit `db68a51` del PR #13.
- **Dos configuraciones de PostgreSQL:**
  - con la durabilidad de producción (`fsync = on`, `synchronous_commit = on`);
  - con la configuración por omisión del PostgreSQL embebido (`fsync = off`, `synchronous_commit = off`), para ver cuánto pesa el commit.

## Resultados

Con durabilidad de producción (`fsync = on`, `synchronous_commit = on`):

| Escenario | Entregas | Segundos por repetición | Mediana (entregas/s) |
|---|---|---|---|
| 1 instancia × 4 workers (por defecto) | 10.000 | 8,38 / 6,24 / 6,32 | 1.583 |
| 1 instancia × 16 workers | 10.000 | 3,09 / 2,98 / 3,34 | 3.232 |
| 4 instancias × 4 workers | 10.000 | 3,50 / 3,41 / 3,43 | 2.918 |
| 4 instancias × 16 workers | 10.000 | 2,37 / 2,31 / 2,15 | 4.335 |
| 1 instancia × 4 workers, receptor de 50 ms | 500 | 6,63 / 6,61 / 6,56 | 76 |
| 1 instancia × 16 workers, receptor de 50 ms | 2.000 | 6,58 / 6,56 / 6,60 | 304 |

Con la configuración por omisión del embebido (`fsync = off`, `synchronous_commit = off`):

| Escenario | Entregas | Segundos por repetición | Mediana (entregas/s) |
|---|---|---|---|
| 1 instancia × 4 workers (por defecto) | 10.000 | 4,43 / 4,29 / 4,29 | 2.332 |
| 1 instancia × 16 workers | 10.000 | 2,36 / 2,28 / 2,28 | 4.379 |
| 4 instancias × 4 workers | 10.000 | 2,46 / 2,45 / 2,45 | 4.075 |
| 4 instancias × 16 workers | 10.000 | 1,94 / 1,85 / 1,84 | 5.417 |
| 1 instancia × 4 workers, receptor de 50 ms | 500 | 6,50 / 6,49 / 6,50 | 77 |
| 1 instancia × 16 workers, receptor de 50 ms | 2.000 | 6,52 / 6,53 / 6,52 | 307 |

Tras la última repetición con durabilidad de producción (2.000 entregas), `deliveries` tenía 4.119 tuplas muertas. Son unas dos por entrega: una del reclamo y otra del resultado, como anticipaba el riesgo de bloat del ADR 0006.

**Lectura:**

- **El receptor manda.** Con un receptor de 50 ms, 4 workers completan 76 entregas/s y 16 completan 304. El máximo teórico es de 80 y 320 (workers ÷ 0,05 s). La cola agrega unos 3 ms por entrega y worker: 500 entregas entre 4 workers a 50 ms dan 6,25 s ideales, y se midieron unos 6,6 s, incluido un sondeo de 100 ms al final.
- **La cola sola, con la configuración por defecto**, vacía 1.583 entregas/s con durabilidad de producción. Es unas 20 veces lo que esos mismos 4 workers pueden entregar a un receptor de 50 ms.
- **Escala con workers e instancias**, pero no en proporción. Con 64 workers en 4 instancias llega a 4.335 entregas/s. Cada entrega cuesta al menos dos transacciones (el reclamo, compartido por lote, y el resultado), así que el commit pesa: con `fsync` y commit síncrono desactivados, el escenario por defecto sube de 1.583 a 2.332.

## Decisión

Usamos PostgreSQL como cola de entregas, tal como la diseñó el ADR 0006. No agregamos Redis ni RabbitMQ.

## Motivo

- La capacidad medida de la cola supera en más de un orden de magnitud lo que los workers pueden entregar a receptores reales. El cuello de botella es el HTTP saliente (hasta 15 s por intento, ADR 0003), no PostgreSQL.
- Un broker separaría el evento de sus entregas: se perdería el fan-out atómico del ADR 0003 (D1) y aparecería el problema de la doble escritura entre la base y el broker.
- Un broker es otro servicio que operar y que este equipo no puede correr.

## Alternativas consideradas

- **Redis (listas o streams):** más rendimiento por operación. Se descarta porque no hace falta según las mediciones, porque la durabilidad depende de su configuración de persistencia, y porque obliga a un outbox para no perder entregas entre la base y Redis.
- **RabbitMQ:** reintentos con colas de espera y confirmaciones nativas. Se descarta por lo mismo: otro servicio, doble escritura, y el historial de intentos y la cola de fallidos tendrían que seguir en PostgreSQL igual.

## Límites de esta medición

- La aplicación y la base están en la misma máquina. Con una base administrada en otra máquina, cada transacción suma la latencia de red; hay que medirlo en el entorno de despliegue.
- El hardware de los runners de GitHub varía entre ejecuciones: otra corrida anterior tocó otro modelo de CPU. Las cifras valen como orden de magnitud, no como valores exactos.
- No hubo carga simultánea de la API, ni fan-out a varios endpoints, ni payloads grandes, ni fallos con reintentos.
- Las entregas del benchmark usan UUIDv4 de PostgreSQL (`gen_random_uuid()`), no los UUIDv7 de la aplicación.

## Consecuencias

- Positivas: una sola fuente de verdad, fan-out atómico, sin infraestructura nueva y con el historial completo en la misma base.
- Negativas: el rendimiento de la cola depende del commit de PostgreSQL, y cada entrega deja tuplas muertas que el autovacuum tiene que limpiar.
- A partir de ahora: se vuelve a medir con el cliente HTTP real y en el entorno de despliegue. Esta decisión se revisa si esas mediciones muestran que la cola, y no el envío, limita el rendimiento. El tamaño de `deliveries` y el autovacuum se vigilan con métricas cuando se implemente la observabilidad.
