package com.angelitot.chasqui.tenants;

import static org.assertj.core.api.Assertions.assertThat;

import com.angelitot.chasqui.ApiTestBase;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Alta de tenants, emisión de claves y autenticación, por HTTP contra PostgreSQL real. */
class TenantsApiTests extends ApiTestBase {

  @Test
  void creaElTenantYDevuelveLaPrimeraClaveUnaSolaVez() throws Exception {
    Response response = postJson("/v1/admin/tenants", ADMIN_KEY, "{\"name\":\"Acme\"}");

    assertThat(response.status()).isEqualTo(201);
    assertThat(response.header("Cache-Control")).contains("no-store");
    JsonNode json = response.json();
    assertThat(json.get("tenant").get("name").asText()).isEqualTo("Acme");
    assertThat(json.get("tenant").get("status").asText()).isEqualTo("active");
    assertThat(json.get("tenant").get("created_at").asText())
        .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    JsonNode apiKey = json.get("api_key");
    String key = apiKey.get("key").asText();
    assertThat(key).matches("chq_[A-Za-z0-9_-]{43}");
    assertThat(apiKey.get("key_hint").asText()).isEqualTo(key.substring(0, 8));
    assertThat(apiKey.get("name").asText()).isEqualTo("inicial");

    // En la base solo está el SHA-256: la clave en claro no se guarda en ningún lado.
    byte[] stored =
        jdbc.queryForObject(
            "SELECT key_hash FROM api_keys WHERE id = ?::uuid",
            byte[].class,
            apiKey.get("id").asText());
    byte[] expected =
        MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII));
    assertThat(stored).isEqualTo(expected);
  }

  @Test
  void laAdministracionExigeLaClaveAdmin() {
    TenantFixture tenant = newTenant("Aislado");
    String body = "{\"name\":\"Otro\"}";

    Response sinClave = postJson("/v1/admin/tenants", null, body);
    Response clavePorOtraVia = postJson("/v1/admin/tenants", "mala-clave", body);
    Response claveDeTenant = postJson("/v1/admin/tenants", tenant.key(), body);

    for (Response response : List.of(sinClave, clavePorOtraVia, claveDeTenant)) {
      assertThat(response.status()).isEqualTo(401);
      assertThat(response.header("WWW-Authenticate")).isEqualTo("Bearer");
      assertThat(response.header("Content-Type")).startsWith("application/problem+json");
      assertThat(response.text("code")).isEqualTo("unauthenticated");
    }
  }

  @Test
  void laClaveAdminNoSirveEnLosEndpointsDeTenant() {
    Response response = get("/v1/events", ADMIN_KEY);

    assertThat(response.status()).isEqualTo(401);
  }

  @Test
  void rechazaPeticionesMalFormadasEnElAlta() {
    assertThat(postJson("/v1/admin/tenants", ADMIN_KEY, "{}").status()).isEqualTo(400);
    assertThat(postJson("/v1/admin/tenants", ADMIN_KEY, "{\"name\":\"\"}").status()).isEqualTo(400);
    assertThat(postJson("/v1/admin/tenants", ADMIN_KEY, "{\"name\":5}").status()).isEqualTo(400);
    assertThat(postJson("/v1/admin/tenants", ADMIN_KEY, "{not json").status()).isEqualTo(400);
    Response unknown = postJson("/v1/admin/tenants", ADMIN_KEY, "{\"name\":\"X\",\"extra\":1}");
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(unknown.json().get("errors").get(0).get("field").asText()).isEqualTo("extra");

    Response notJson =
        send("POST", "/v1/admin/tenants", ADMIN_KEY, "text/plain", "x".getBytes(), new String[0]);
    assertThat(notJson.status()).isEqualTo(415);
    assertThat(notJson.text("code")).isEqualTo("unsupported-media-type");
  }

  @Test
  void unaClaveRevocadaOVencidaOInexistenteRespondeIgual401() {
    TenantFixture revoked = newTenant("Revocada");
    jdbc.update("UPDATE api_keys SET revoked_at = now() WHERE tenant_id = ?::uuid", revoked.id());
    TenantFixture expired = newTenant("Vencida");
    jdbc.update(
        "UPDATE api_keys SET expires_at = created_at + interval '1 millisecond' WHERE tenant_id ="
            + " ?::uuid",
        expired.id());
    String unknownKey = "chq_" + "A".repeat(43);

    Response r1 = get("/v1/events", revoked.key());
    Response r2 = get("/v1/events", expired.key());
    Response r3 = get("/v1/events", unknownKey);
    Response r4 = get("/v1/events", null);
    Response r5 = get("/v1/events", "no-tiene-el-formato");

    for (Response response : List.of(r1, r2, r3, r4, r5)) {
      assertThat(response.status()).isEqualTo(401);
      assertThat(response.header("WWW-Authenticate")).isEqualTo("Bearer");
      assertThat(response.text("code")).isEqualTo("unauthenticated");
      // El detalle es el mismo: no revela cuál de los casos fue.
      assertThat(response.text("detail")).isEqualTo(r1.text("detail"));
    }
  }

  @Test
  void unTenantSuspendidoRecibe403() {
    TenantFixture tenant = newTenant("Suspendido");
    jdbc.update("UPDATE tenants SET status = 'suspended' WHERE id = ?::uuid", tenant.id());

    Response response = get("/v1/events", tenant.key());

    assertThat(response.status()).isEqualTo(403);
    assertThat(response.text("code")).isEqualTo("tenant-suspended");
  }

  @Test
  void emiteOtraClaveYRespetaElMaximoDeClavesActivas() {
    TenantFixture tenant = newTenant("ConVariasClaves");
    String path = "/v1/admin/tenants/" + tenant.id() + "/api-keys";

    Response second = postJson(path, ADMIN_KEY, "{\"name\":\"ci\"}");

    assertThat(second.status()).isEqualTo(201);
    String secondKey = second.json().get("api_key").get("key").asText();
    assertThat(secondKey).isNotEqualTo(tenant.key());
    assertThat(get("/v1/events", secondKey).status()).isEqualTo(200);
    assertThat(get("/v1/events", tenant.key()).status()).isEqualTo(200);

    for (int i = 0; i < 3; i++) {
      assertThat(postJson(path, ADMIN_KEY, "{\"name\":\"k" + i + "\"}").status()).isEqualTo(201);
    }
    Response sixth = postJson(path, ADMIN_KEY, "{\"name\":\"una-mas\"}");
    assertThat(sixth.status()).isEqualTo(409);
    assertThat(sixth.text("code")).isEqualTo("limit-reached");
  }

  @Test
  void emitirClaveParaUnTenantInexistenteEs404() {
    String path = "/v1/admin/tenants/" + UUID.randomUUID() + "/api-keys";

    assertThat(postJson(path, ADMIN_KEY, "{\"name\":\"x\"}").status()).isEqualTo(404);
    assertThat(
            postJson("/v1/admin/tenants/no-es-uuid/api-keys", ADMIN_KEY, "{\"name\":\"x\"}")
                .status())
        .isEqualTo(404);
  }
}
