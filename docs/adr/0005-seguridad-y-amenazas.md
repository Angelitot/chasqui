# ADR 0005: Modelo de amenazas y decisiones de seguridad

- **Estado**: Aceptado
- **Fecha**: 2026-12-07

## Contexto

Chasqui recibe datos de sus clientes y hace peticiones HTTP salientes a URLs que esos clientes eligen. Eso lo expone a dos familias de riesgo: el acceso indebido a datos de otros tenants y el uso de Chasqui como plataforma para atacar redes internas o a terceros.

- **Activos:** los payloads de eventos, las API keys, los secretos de firma de webhooks, el aislamiento entre tenants y la disponibilidad del servicio.
- **Actores:**
  - un atacante externo sin clave;
  - un tenant malicioso con una clave válida;
  - un receptor de webhooks malicioso;
  - un atacante que intenta usar los endpoints de administración;
  - alguien que obtiene una copia de la base de datos (backup o volcado) sin las variables de entorno.

## Amenazas y mitigaciones

| Amenaza | Mitigación | Riesgo residual |
|---|---|---|
| Robo de API keys desde la base | Solo se guarda su SHA-256 (D1) | Ninguno práctico: la clave tiene 256 bits aleatorios |
| Filtración de una API key (repositorio, logs) | Prefijo `chq_` detectable por secret scanning; rotación sin corte; revocación inmediata; nunca se loguea `Authorization` | Uso indebido hasta que se revoque |
| Falsificación de webhooks con secretos robados de la base | Secretos cifrados con una clave que no está en la base (D2) | Si se filtran a la vez la base y la clave maestra, hay que rotar todos los secretos |
| Un tercero envía webhooks falsos al receptor | Firma HMAC-SHA256 (D3) | El receptor debe verificarla |
| Repetición de un webhook capturado | Timestamp firmado más deduplicación por `webhook-id` en el receptor | Depende de que el receptor aplique la tolerancia |
| SSRF: el tenant registra una URL interna o de metadatos de la nube | Validación al registrar y en cada intento, con la IP fijada y sin redirecciones (D4) | Rangos bloqueados mal configurados; se cubren con tests por rango |
| SSRF por DNS rebinding | Se resuelve una vez, se valida esa IP y se conecta a esa IP | Ninguno conocido si la conexión usa la IP validada |
| Lectura o escritura de recursos de otro tenant | `tenant_id` en la PK y las FK (ADR 0002), filtro en cada consulta, `404` uniforme, tests de acceso cruzado (D5) | Un error de código sin test; mitigable con RLS (pregunta abierta) |
| Enumeración de ids | UUIDv7 con 74 bits aleatorios; recursos ajenos responden `404` | Un UUIDv7 revela su instante de creación |
| Abuso por volumen en la ingesta | Límite por API key (D6), tope de cuerpo leído al recibir, límites de endpoints, tipos y página | Con varias instancias, el límite por instancia se multiplica |
| Chasqui como amplificador contra un tercero | Fan-out acotado: como máximo 20 endpoints × 14 intentos = 280 peticiones por evento aceptado, sin contar reprocesamientos manuales, más límite de concurrencia por host de destino | Un tenant puede apuntar endpoints a una víctima; ver pregunta abierta sobre verificación de URLs |
| Receptor lento o que responde enorme | Límite duro de 15 s, lectura máxima de 1 KiB, sin seguir redirecciones (ADR 0003) | Ninguno relevante |
| Fuga de información por Actuator | Actuator va en un puerto de gestión (8081) que no se publica. El puerto público solo ofrece `/healthz`, sin detalles. La interfaz de Prometheus se publica solo en `127.0.0.1` | `/healthz` revela si el servicio y su base están disponibles; el puerto de gestión no tiene autenticación y depende del aislamiento de red |
| Datos sensibles en logs | Solo se loguean ids y metadatos; nunca payloads, secretos, claves ni cuerpos de respuesta; el `correlationId` ya se sanea | Payloads con datos personales siguen en la base; la retención es una pregunta abierta |
| Credenciales en la URL del webhook | Se rechazan las URLs con `usuario:clave@` | Ninguno |
| Alta de tenants por un tercero | Clave de administración por variable de entorno, comparada en tiempo constante; sin la variable, los endpoints no existen (D7) | Quien obtenga la clave puede crear tenants hasta que se cambie |

## Decisiones

### D1. API keys: aleatorias, con prefijo y guardadas como SHA-256

Formato: `chq_` seguido de 43 caracteres base64url, que codifican 32 bytes de `SecureRandom`. Se muestra una sola vez. Se guarda el SHA-256 de la clave completa, que se busca por el índice único, y un `key_hint` con los primeros 8 caracteres.

- **A. SHA-256 (recomendada).** Con 256 bits aleatorios no hay diccionario ni fuerza bruta posibles, así que un hash rápido basta. Es una consulta por índice por petición, sin cache y con revocación inmediata.
- **B. Argon2id o bcrypt.** Diseñados para contraseñas de baja entropía; aquí no aportan seguridad. Costos: CPU alta por petición, y como no se puede buscar por hash haría falta un prefijo de búsqueda y una comparación más.

**Rotación:** cada tenant puede tener varias claves activas (límite propuesto: 5). Para rotar se crea la nueva, se despliega en el cliente y se revoca la vieja. `expires_at` es opcional. Una clave revocada o vencida responde `401` sin decir cuál de los dos casos es.

### D2. Secretos de firma cifrados en la aplicación

Formato del secreto: `whsec_` seguido del base64 de 32 bytes aleatorios. Se muestra al crear el endpoint y al rotar.

- **A. AES-256-GCM con una clave maestra de la variable `CHASQUI_SECRETS_KEY` (recomendada).** Una copia de la base no basta para firmar webhooks falsos. Se usa como dato asociado `tenant_id || endpoint_id`, así que un cifrado copiado a otra fila no descifra. `key_version` permite rotar la clave maestra volviendo a cifrar en segundo plano. Costos: una variable de entorno crítica más; perderla obliga a rotar todos los secretos de webhooks.
- **B. Texto plano en la base**, confiando en sus permisos y en el cifrado de disco. Es más simple. Costo: cualquier backup filtrado permite falsificar webhooks de todos los tenants.

**Rotación del secreto de un endpoint:** el anterior recibe `expires_at` = ahora + 24 h, y durante ese periodo se firma con los dos.

### D3. Firma con el esquema Standard Webhooks

Cabeceras de cada intento:
- `webhook-id`: el id del evento, igual en todos los intentos.
- `webhook-timestamp`: los segundos Unix del intento.
- `webhook-signature`: `v1,` seguido del base64 de `HMAC-SHA256(secreto, "{webhook-id}.{webhook-timestamp}.{cuerpo}")`. Durante una rotación van varias firmas separadas por espacio.

Se recomienda al receptor:
- verificar la firma en tiempo constante, con cada uno de sus secretos;
- rechazar los timestamps con más de 5 minutos de diferencia;
- deduplicar por `webhook-id`.

- **A. Standard Webhooks (recomendada).** Es una especificación abierta, con librerías de verificación para varios lenguajes, y no hay criptografía propia que diseñar. Costo: hay que seguir sus nombres y formatos.
- **B. Esquema propio** (por ejemplo, `Chasqui-Signature: t=...,v1=...`). Libertad total. Costos: cada receptor escribe su verificador, y un detalle mal especificado (qué se firma, codificación) abre huecos.

### D4. SSRF: validación en la aplicación con la IP fijada

**Al registrar o cambiar una URL:**
- `https` obligatorio; `http` solo con `chasqui.webhooks.allow-http=true`, para desarrollo;
- sin credenciales ni fragmento;
- puerto 443 por omisión, con lista configurable;
- si el host es una IP literal, no puede estar en un rango bloqueado.

**En cada intento:**
- se resuelve el host;
- si alguna dirección resuelta está en un rango bloqueado, el intento es `permanent_failure` con `destination_blocked`;
- se conecta a la IP validada, manteniendo el hostname en SNI y en `Host`;
- no se siguen redirecciones;
- la IP se registra en `delivery_attempts.destination_ip`.

**Rangos bloqueados**, según los registros IANA de direcciones de propósito especial:
- IPv4: `0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16` (incluye metadatos de la nube), `172.16.0.0/12`, `192.0.0.0/24`, `192.0.2.0/24`, `192.168.0.0/16`, `198.18.0.0/15`, `198.51.100.0/24`, `203.0.113.0/24`, `224.0.0.0/4`, `240.0.0.0/4`.
- IPv6: `::/128`, `::1/128`, `fc00::/7`, `fe80::/10`, `ff00::/8`, `2001:db8::/32`.
- Las direcciones con IPv4 embebida (`::ffff:0:0/96`, `64:ff9b::/96`) se evalúan por esa IPv4.

Los tests entregan a `127.0.0.1`, así que solo el perfil de test activa `chasqui.webhooks.allow-private-destinations=true`. Por omisión está en `false`, y activarlo deja un warning en el log.

- **A. Validación en la aplicación (adoptada).** No requiere infraestructura extra, que este equipo no puede correr, y se prueba con tests de comportamiento. Costos: hay que cubrir todos los casos, y el `HttpClient` del JDK no permite fijar la IP por cliente (su resolver configurable, JEP 418, es global a la JVM y también afectaría la conexión a la base). Por eso hace falta un cliente HTTP con resolver por instancia.
- **B. Proxy de salida dedicado** (por ejemplo, Smokescreen) que aplica la política en red. Aísla mejor y la aplicación no puede saltárselo por error. Costos: un componente más que desplegar y operar, y no puede ejecutarse en este equipo.

Se adopta A ahora; B queda como endurecimiento en producción.

**Cliente HTTP saliente (decidido): Apache HttpClient 5** (`org.apache.httpcomponents.client5:httpclient5`), con un `DnsResolver` propio por instancia que resuelve, valida y entrega solo direcciones permitidas. La versión la gestiona el BOM de Spring Boot (5.6.5 en Spring Boot 4.2.0). Al configurarlo:
- se desactivan las redirecciones y los reintentos automáticos: los reintentos son solo los del ADR 0003;
- no se toma el proxy del sistema, que resolvería el nombre fuera del control de la aplicación;
- el límite total de 15 s lo impone la aplicación cancelando la petición, porque los timeouts de conexión y de respuesta no acotan la duración completa.

### D5. Aislamiento entre tenants en la aplicación, impuesto por FK y tests

- **A. Filtro por `tenant_id` en cada consulta, FK compuestas y tests de acceso cruzado obligatorios (recomendada).** Es simple y explícito. Las FK impiden referencias cruzadas aunque haya un error de código. Costo: un `SELECT` sin filtro y sin test filtraría datos.
- **B. Row-Level Security de PostgreSQL** con `SET LOCAL app.tenant_id` en cada transacción. Es una defensa en profundidad dentro de la base. Costos: el worker necesita un rol que se la salte, cada transacción debe fijar la variable (un olvido devuelve vacío o falla), y depurar es más difícil.

### D6. Límite de eventos por segundo en memoria, por API key

- **A. Token bucket en memoria por instancia (recomendada mientras haya una sola instancia).** Sin escrituras extra; con `429` y `Retry-After`. Costos: con N instancias el límite real es N veces el configurado, y se reinicia al reiniciar.
- **B. Contador en PostgreSQL** (por ventana de un segundo, con `ON CONFLICT DO UPDATE`). Es exacto entre instancias. Costos: una escritura más por petición, y contención en las claves con mucho tráfico.

El valor del límite no se fija aquí: se decide después de medir (ADR 0003).

### D7. Endpoints de administración con una clave del entorno

**Decidido.** `POST /v1/admin/tenants`, `POST /v1/admin/tenants/{tenant_id}/api-keys` (enmienda del 2026-12-07 al ADR 0004) y cualquier ruta futura bajo `/v1/admin/` se autentican con `Authorization: Bearer <clave de administración>`:

- la clave se lee solo de la variable de entorno `CHASQUI_ADMIN_KEY`; nunca está en el repositorio ni en la base, y nunca se loguea;
- si la variable no está definida o está vacía, los endpoints de administración quedan deshabilitados y responden `404`;
- si está definida con menos de 32 caracteres, la aplicación no arranca;
- la comparación es en tiempo constante: `MessageDigest.isEqual` sobre el SHA-256 de ambos valores, para no revelar tampoco la longitud;
- la clave de administración no sirve en los endpoints de tenant, y una API key de tenant no sirve en los de administración;
- cada alta queda en el log con el id del tenant y el `correlationId`.

Para rotarla se cambia la variable y se reinicia. Es una sola clave compartida, sin usuarios ni permisos, y esos endpoints salen por el mismo puerto que la API. En producción conviene dejar la variable sin definir cuando no se estén dando altas.

## Consecuencias

- `.env.example` sumará `CHASQUI_SECRETS_KEY` cuando se implemente D2, y `CHASQUI_ADMIN_KEY`, sin valor, cuando se implemente D7.
- Las pruebas de seguridad son de comportamiento: acceso cruzado por endpoint, cada rango bloqueado, redirecciones, firma verificada con una implementación de referencia y clave revocada.
- La plataforma de despliegue debe apuntar su healthcheck a `/healthz` y no publicar el puerto 8081.

## Preguntas abiertas

1. ¿RLS como segunda capa de aislamiento (D5-B) antes de exponer el servicio a terceros?
2. ¿Se verifica la propiedad de una URL antes de enviarle eventos, con un desafío como el de otros servicios de webhooks? Reduce el uso como amplificador, pero suma fricción.
3. ¿Qué puertos de destino se permiten además del 443?
4. ¿Qué límite de concurrencia por host de destino se aplica, y cómo se configura?
5. ¿El secreto de firma se puede volver a consultar por API, o solo se muestra al crear y al rotar, como propone D2?
