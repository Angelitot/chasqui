# ADR 0001: PostgreSQL como único motor en todos los entornos

- **Estado**: Aceptado
- **Fecha**: 2026-12-06

## Contexto

Chasqui garantiza la entrega al menos una vez y guarda el historial de intentos. Su corrección depende de comportamientos concretos de la base de datos: constraints únicos para la idempotencia, `INSERT ... ON CONFLICT`, bloqueo de filas para que varios workers no tomen la misma entrega, `timestamptz` y la semántica transaccional ante errores.

Es habitual usar una base en memoria (H2) en los tests y PostgreSQL en producción. Esos motores difieren justo en esos puntos: en PostgreSQL un error aborta toda la transacción y en H2 no; la sintaxis y el soporte de `ON CONFLICT`, `FOR UPDATE SKIP LOCKED` y `timestamptz` no son equivalentes.

## Decisión

Usamos PostgreSQL en desarrollo, test y producción. En desarrollo y en las pruebas corre como binarios reales de PostgreSQL 17 embebidos en proceso (zonky `embedded-postgres`), sin Docker. No usamos H2 ni ninguna otra base en memoria, y los tests nunca se conectan a bases remotas.

## Motivo

Un test verde tiene que significar que el código funciona contra el motor de producción. Con dos motores, los tests pueden pasar con un comportamiento que en producción falla, justo en la idempotencia y la concurrencia, que es lo que el servicio promete.

## Alternativas consideradas

- **H2 en modo compatibilidad PostgreSQL**: rápido y sin Docker, pero solo imita parte del dialecto y no reproduce el aborto de transacción ni el bloqueo de filas.
- **Testcontainers PostgreSQL**: más cercano a producción, pero exige Docker, que el equipo de desarrollo no ejecuta. Queda como alternativa si cambia esa restricción.
- **Base PostgreSQL compartida o remota para tests**: estado compartido entre ejecuciones, depende de la red y expone credenciales.

## Consecuencias

- Positivas: un solo dialecto SQL; las migraciones Flyway se prueban tal como se ejecutan en producción; los tests detectan errores de concurrencia e idempotencia reales.
- Negativas: los binarios embebidos son PostgreSQL real pero no el mismo proceso empaquetado que en producción; el arranque de los tests de integración es más lento.
- A partir de ahora: SQL y migraciones se escriben solo para PostgreSQL; la versión mayor de PostgreSQL (17) se fija igual en los binarios embebidos, en el entorno local y en producción.

## Actualización (2026-12-06)

La decisión no cambia: PostgreSQL sigue siendo el único motor en desarrollo, test y producción. Cambia solo cómo se obtiene en desarrollo y en las pruebas: se usa PostgreSQL embebido (`io.zonky.test` `embedded-postgres`, binarios reales de PostgreSQL 17) en lugar de Testcontainers. El motivo es que el equipo de desarrollo no puede ejecutar Docker ni WSL, por falta de recursos para correrlos junto a otros programas. El CI de GitHub Actions usa el mismo PostgreSQL embebido para las pruebas y verifica además el `Dockerfile` y el `docker-compose.yml`, que existen para el despliegue.
