# Chasqui: reglas del proyecto

Servicio de notificaciones y webhooks con reintentos: una API recibe eventos de un cliente y garantiza su entrega al menos una vez a las URLs de webhook suscritas, con historial de intentos. Repositorio público: Angelitot/chasqui. Desarrollo en Windows con PowerShell.

## Stack (fijo)

- Java 21, Spring Boot **4.2.0** (última estable en Maven Central, verificada el 2026-12-06), Maven Wrapper (`mvnw`).
- PostgreSQL, Flyway, Spring JDBC. Sin JPA salvo que un ADR lo justifique.
- Un solo motor de base de datos en desarrollo, test y producción (ver `docs/adr/0001-base-de-datos.md`).

## Código

- Paquetes por funcionalidad (`events`, `deliveries`, `tenants`, `webhooks`), no por tipo de clase.
- Máximo 400 líneas por archivo; el CI lo verifica.
- Secretos solo por variables de entorno, nunca en el repo. Mantener `.env.example` al día.
- Observabilidad desde el primer endpoint: logs JSON con `correlationId` y métricas con Micrometer.

## Base de datos

- Migraciones Flyway inmutables: una migración publicada no se edita, se corrige con otra nueva.
- SQL de PostgreSQL. Constraints con nombre explícito. Fechas en `timestamptz` y en UTC.
- En PostgreSQL una excepción aborta la transacción. Para idempotencia: `INSERT ... ON CONFLICT DO NOTHING RETURNING` y decidir por el resultado. No capturar `DuplicateKeyException`.

## Pruebas

- Pruebas de comportamiento real: HTTP y base de datos con Testcontainers PostgreSQL. Nunca contra bases remotas.
- Prohibidos los tests que leen archivos fuente para comprobar texto.
- Cada aserción nueva se falsifica: reintroducir el defecto, verla fallar y restaurar.
- No desactivar tests para lograr un build verde.

## Git

- Una rama por tarea, pull request a `main`. Nada de commits directos a `main`, force push ni `reset --hard`.
- Commits pequeños, en español, en imperativo, con prefijo `feat`, `fix`, `docs`, `test`, `refactor` o `chore`.
- Commits y PR solo a nombre de Angelito: nunca agregar `Co-Authored-By`, "Generated with Claude Code", enlaces de sesión ni ninguna otra atribución.

## Documentación

- Solo `README.md`, `ARCHITECTURE.md`, `RUNBOOK.md` y ADRs en `docs/adr/`. No crear otros `.md` sin pedirlo.

## Forma de trabajo

- Un cambio que toca esquema, seguridad o contrato público: plan breve y esperar OK antes de escribir.
- Buscar por símbolo o texto exacto; no releer archivos ya leídos; la salida larga va a un archivo.
- No instalar nada global ni tocar servicios remotos sin preguntar.

## Reporte final de cada tarea (corto)

- **Cambios**: qué se hizo.
- **Pruebas**: comando ejecutado y resultado, con Failures, Errors y Skipped por separado.
- **Falsificación**: qué defecto se reintrodujo y qué test falló.
- **Sin resolver**: lo pendiente o dudoso.
