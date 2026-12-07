# Chasqui

Cuando una aplicación tiene que avisar a otros sistemas por webhooks, una llamada que falla por un error de red o porque el receptor está caído se pierde en silencio. Chasqui será un servicio que recibe esos eventos y los entrega al menos una vez a cada URL suscrita, con reintentos y un historial de intentos consultable.

## Estado

En construcción. Hoy la aplicación arranca, migra la base con Flyway, expone `/healthz` en el puerto público (8080) y Actuator en el de gestión (8081), da de alta tenants con API keys y acepta eventos de forma idempotente (`POST /v1/events`, `GET /v1/events`, `GET /v1/events/{id}`). También tiene la cola de entregas con workers, lease y reintentos (ADR 0006), todavía sin cliente HTTP real: los workers están desactivados por omisión. Todavía no hay API de webhooks.

## Requisitos

- Java 21. El Maven Wrapper (`./mvnw`) descarga Maven; no hace falta instalarlo.
- No hace falta Docker para desarrollar ni para correr las pruebas: usan un PostgreSQL embebido (binarios de PostgreSQL 17).

## Desarrollo local

Arranca la aplicación con un PostgreSQL embebido cuyos datos se guardan en `.dev-data/` (ignorada por git):

```
./mvnw spring-boot:test-run -Dspring-boot.run.main-class=com.angelitot.chasqui.ChasquiDevApplication
```

- Aplicación: <http://localhost:8080/healthz>
- Gestión: <http://localhost:8081/actuator/health>
- PostgreSQL: `localhost:54329`, usuario y clave `postgres`.
- Para detenerla usa Ctrl+C, que cierra también el PostgreSQL. Para empezar con la base vacía, borra `.dev-data/`.

## Pruebas y calidad

```
./mvnw verify                      # compila y ejecuta las pruebas
./mvnw spotless:check              # comprueba el formato (spotless:apply lo corrige)
bash scripts/check-file-size.sh    # ningún archivo supera 400 líneas
```

## Ejecución con Docker

`docker-compose.yml` define la aplicación, PostgreSQL y Prometheus. Copia `.env.example` a `.env` y ejecuta `docker compose up -d`. La imagen y el compose los verifica el CI (job `docker`); no se han ejecutado en la máquina de desarrollo.

| Puerto | Qué sirve | Publicado por el compose |
|---|---|---|
| 8080 | La aplicación y `/healthz` (solo el estado, incluida la base) | Sí |
| 8081 | Actuator | No; Prometheus lo lee por la red interna |
| 9090 | Interfaz de Prometheus | Solo en `127.0.0.1` |

El healthcheck de la plataforma de despliegue debe apuntar a `/healthz`.

## Configuración

La conexión a la base se define solo por variables de entorno: `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` y `SPRING_DATASOURCE_PASSWORD`. Los workers se configuran con `CHASQUI_WORKER_*` (concurrencia, sondeo, lease, reintentos); los valores por omisión están en `application.properties` y en el ADR 0006.

`CHASQUI_ADMIN_KEY` es la clave de los endpoints `/v1/admin/**`: sin definir, esos endpoints responden 404; con menos de 32 caracteres, la aplicación no arranca. Ver `.env.example`.

## Uso de la API

El contrato completo está en `docs/adr/0004-contrato-api.md`. Con `CHASQUI_ADMIN_KEY` definida (mínimo 32 caracteres):

```
# Alta de un tenant: devuelve su API key una sola vez
curl -X POST localhost:8080/v1/admin/tenants \
  -H "Authorization: Bearer $CHASQUI_ADMIN_KEY" -H "Content-Type: application/json" \
  -d '{"name":"Acme"}'

# Enviar un evento; repetir la petición con la misma Idempotency-Key no lo duplica
curl -X POST localhost:8080/v1/events \
  -H "Authorization: Bearer chq_..." -H "Content-Type: application/json" \
  -H "Idempotency-Key: pedido-42" \
  -d '{"type":"order.created","data":{"order_id":42}}'
```

## Registro

Los logs salen en JSON. Cada petición lleva un `correlationId`: se reutiliza el header `X-Request-Id` si llega, si no se genera, y se devuelve en la respuesta.

## Licencia

MIT.
