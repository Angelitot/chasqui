package com.angelitot.chasqui.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.angelitot.chasqui.ApiTestBase;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/** Aceptación idempotente, lectura, listado y aislamiento de eventos, por HTTP real. */
@ExtendWith(OutputCaptureExtension.class)
class EventsApiTests extends ApiTestBase {

  private static final String BODY = "{\"type\":\"order.created\",\"data\":{\"order_id\":42}}";

  private Response postEvent(TenantFixture tenant, String idempotencyKey, String body) {
    return postJson("/v1/events", tenant.key(), body, "Idempotency-Key", idempotencyKey);
  }

  private int countEvents(TenantFixture tenant) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM events WHERE tenant_id = ?::uuid", Integer.class, tenant.id());
  }

  @Test
  void aceptaElEventoYGuardaPayloadYHuellaDelCuerpo() throws Exception {
    TenantFixture tenant = newTenant("Eventos");

    Response response = postEvent(tenant, "pedido-42", BODY);

    assertThat(response.status()).isEqualTo(202);
    assertThat(response.header("Idempotency-Replayed")).isNull();
    JsonNode json = response.json();
    assertThat(json.get("type").asText()).isEqualTo("order.created");
    assertThat(json.get("created_at").asText()).matches("\\d{4}-\\d{2}-\\d{2}T[\\d:.]{12}Z");
    assertThat(response.header("Location")).isEqualTo("/v1/events/" + json.get("id").asText());
    String payload =
        jdbc.queryForObject(
            "SELECT payload::text FROM events WHERE id = ?::uuid",
            String.class,
            json.get("id").asText());
    assertThat(parse(payload).get("order_id").asInt()).isEqualTo(42);
    byte[] hash =
        jdbc.queryForObject(
            "SELECT request_hash FROM events WHERE id = ?::uuid",
            byte[].class,
            json.get("id").asText());
    assertThat(hash)
        .isEqualTo(
            MessageDigest.getInstance("SHA-256").digest(BODY.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void repetirLaMismaPeticionDevuelveLoMismoSinDuplicar() {
    TenantFixture tenant = newTenant("Reintentos");

    Response first = postEvent(tenant, "k-1", BODY);
    Response second = postEvent(tenant, "k-1", BODY);

    assertThat(second.status()).isEqualTo(202);
    assertThat(second.header("Idempotency-Replayed")).isEqualTo("true");
    assertThat(second.body()).isEqualTo(first.body());
    assertThat(countEvents(tenant)).isEqualTo(1);
  }

  @Test
  void laMismaClaveConOtroCuerpoEs422YNoCambiaNada() {
    TenantFixture tenant = newTenant("Reuso");
    Response first = postEvent(tenant, "k-1", BODY);

    Response second =
        postEvent(tenant, "k-1", "{\"type\":\"order.created\",\"data\":{\"order_id\":43}}");

    assertThat(second.status()).isEqualTo(422);
    assertThat(second.text("code")).isEqualTo("idempotency-key-reused");
    assertThat(countEvents(tenant)).isEqualTo(1);
    // El original sigue intacto.
    assertThat(postEvent(tenant, "k-1", BODY).body()).isEqualTo(first.body());
  }

  @Test
  void laIdempotenciaEsPorTenant() {
    TenantFixture a = newTenant("A");
    TenantFixture b = newTenant("B");

    Response ra = postEvent(a, "misma-clave", BODY);
    Response rb = postEvent(b, "misma-clave", BODY);

    assertThat(ra.status()).isEqualTo(202);
    assertThat(rb.status()).isEqualTo(202);
    assertThat(rb.header("Idempotency-Replayed")).isNull();
    assertThat(rb.text("id")).isNotEqualTo(ra.text("id"));
  }

  @Test
  void laClaveDeIdempotenciaEsObligatoriaYValida() {
    TenantFixture tenant = newTenant("Claves");

    Response missing = postJson("/v1/events", tenant.key(), BODY);
    assertThat(missing.status()).isEqualTo(400);
    assertThat(missing.text("code")).isEqualTo("idempotency-key-missing");

    for (String invalid : List.of("tiene espacio", "x".repeat(256))) {
      Response response = postEvent(tenant, invalid, BODY);
      assertThat(response.status()).as(invalid).isEqualTo(400);
      assertThat(response.text("code")).isEqualTo("idempotency-key-invalid");
    }
    assertThat(postEvent(tenant, "x".repeat(255), BODY).status()).isEqualTo(202);
    assertThat(countEvents(tenant)).isEqualTo(1);
  }

  @Test
  void validaElCuerpoDelEvento() {
    TenantFixture tenant = newTenant("Validacion");
    List<String> invalid =
        List.of(
            "",
            "no es json",
            "[]",
            "{}",
            "{\"type\":\"order.created\"}",
            "{\"data\":{}}",
            "{\"type\":\"order.created\",\"data\":[]}",
            "{\"type\":\"order.created\",\"data\":\"texto\"}",
            "{\"type\":\"Order Created\",\"data\":{}}",
            "{\"type\":\"order.\",\"data\":{}}",
            "{\"type\":7,\"data\":{}}",
            "{\"type\":\"order.created\",\"data\":{},\"extra\":true}");

    for (String body : invalid) {
      Response response = postEvent(tenant, "k-" + UUID.randomUUID(), body);
      assertThat(response.status()).as(body).isEqualTo(400);
      assertThat(response.text("code")).as(body).isEqualTo("invalid-request");
    }
    Response unknown =
        postEvent(tenant, "k-extra", "{\"type\":\"a.b\",\"data\":{},\"extra\":true}");
    assertThat(unknown.json().get("errors").get(0).get("field").asText()).isEqualTo("extra");
    assertThat(countEvents(tenant)).isZero();
  }

  @Test
  void exigeJsonYLimitaElTamano() {
    TenantFixture tenant = newTenant("Limites");

    Response notJson =
        send(
            "POST",
            "/v1/events",
            tenant.key(),
            "text/plain",
            BODY.getBytes(StandardCharsets.UTF_8),
            "Idempotency-Key",
            "k-1");
    assertThat(notJson.status()).isEqualTo(415);
    assertThat(notJson.text("code")).isEqualTo("unsupported-media-type");

    String big = "{\"type\":\"a.b\",\"data\":{\"x\":\"" + "a".repeat(300 * 1024) + "\"}}";
    Response tooLarge = postEvent(tenant, "k-2", big);
    assertThat(tooLarge.status()).isEqualTo(413);
    assertThat(tooLarge.text("code")).isEqualTo("payload-too-large");

    String atLimit = "{\"type\":\"a.b\",\"data\":{\"x\":\"" + "a".repeat(200 * 1024) + "\"}}";
    assertThat(postEvent(tenant, "k-3", atLimit).status()).isEqualTo(202);
    assertThat(countEvents(tenant)).isEqualTo(1);
  }

  @Test
  void peticionesSimultaneasConLaMismaClaveCreanUnSoloEvento() throws Exception {
    TenantFixture tenant = newTenant("Concurrencia");
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Response>> futures = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      Callable<Response> call =
          () -> {
            start.await();
            return postEvent(tenant, "carrera", BODY);
          };
      futures.add(pool.submit(call));
    }
    start.countDown();

    List<Response> responses = new ArrayList<>();
    for (Future<Response> future : futures) {
      responses.add(future.get());
    }
    pool.shutdown();

    assertThat(responses).allSatisfy(r -> assertThat(r.status()).isEqualTo(202));
    assertThat(responses.stream().map(r -> r.text("id")).distinct()).hasSize(1);
    assertThat(responses.stream().filter(r -> r.header("Idempotency-Replayed") == null)).hasSize(1);
    assertThat(countEvents(tenant)).isEqualTo(1);
  }

  @Test
  void consultaUnEventoConSusDatosYConteoDeEntregas() {
    TenantFixture tenant = newTenant("Detalle");
    String id = postEvent(tenant, "k-1", BODY).text("id");

    Response response = get("/v1/events/" + id, tenant.key());

    assertThat(response.status()).isEqualTo(200);
    JsonNode json = response.json();
    assertThat(json.get("id").asText()).isEqualTo(id);
    assertThat(json.get("type").asText()).isEqualTo("order.created");
    assertThat(json.get("data").get("order_id").asInt()).isEqualTo(42);
    JsonNode deliveries = json.get("deliveries");
    for (String state : List.of("pending", "in_flight", "succeeded", "dead", "canceled")) {
      assertThat(deliveries.get(state).asInt()).as(state).isZero();
    }
  }

  @Test
  void unRecursoDeOtroTenantOInexistenteEs404() {
    TenantFixture a = newTenant("Dueno");
    TenantFixture b = newTenant("Intruso");
    String id = postEvent(a, "k-1", BODY).text("id");

    Response cross = get("/v1/events/" + id, b.key());
    Response missing = get("/v1/events/" + UUID.randomUUID(), b.key());
    Response notUuid = get("/v1/events/no-es-uuid", b.key());

    for (Response response : List.of(cross, missing, notUuid)) {
      assertThat(response.status()).isEqualTo(404);
      assertThat(response.text("code")).isEqualTo("not-found");
    }
    assertThat(get("/v1/events", b.key()).json().get("data")).isEmpty();
  }

  @Test
  void listaDelMasNuevoAlMasViejoConCursorYFiltroPorTipo() throws Exception {
    TenantFixture tenant = newTenant("Listado");
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      String type = i % 2 == 0 ? "order.created" : "order.paid";
      String body = "{\"type\":\"" + type + "\",\"data\":{\"n\":" + i + "}}";
      ids.add(postEvent(tenant, "k-" + i, body).text("id"));
      Thread.sleep(3);
    }
    List<String> newestFirst = new ArrayList<>(ids);
    java.util.Collections.reverse(newestFirst);

    List<String> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      Response page =
          get("/v1/events?limit=2" + (cursor == null ? "" : "&cursor=" + cursor), tenant.key());
      assertThat(page.status()).isEqualTo(200);
      page.json().get("data").forEach(e -> seen.add(e.get("id").asText()));
      JsonNode next = page.json().get("next_cursor");
      cursor = next.isNull() ? null : next.asText();
      pages++;
    } while (cursor != null);

    assertThat(seen).containsExactlyElementsOf(newestFirst);
    assertThat(pages).isEqualTo(3);

    Response onlyPaid = get("/v1/events?type=order.paid", tenant.key());
    assertThat(onlyPaid.json().get("data")).hasSize(2);
    assertThat(onlyPaid.json().get("next_cursor").isNull()).isTrue();
    assertThat(get("/v1/events", tenant.key()).json().get("data")).hasSize(5);
  }

  @Test
  void rechazaParametrosDeListadoInvalidos() {
    TenantFixture tenant = newTenant("Parametros");

    for (String query :
        List.of("limit=0", "limit=101", "limit=abc", "cursor=!!!", "cursor=aGVsbG8", "type=MAL")) {
      Response response = get("/v1/events?" + query, tenant.key());
      assertThat(response.status()).as(query).isEqualTo(400);
      assertThat(response.text("code")).as(query).isEqualTo("invalid-request");
    }
    assertThat(get("/v1/events?limit=100", tenant.key()).status()).isEqualTo(200);
  }

  @Test
  void creaUnaEntregaPorEndpointHabilitadoYSuscritoDelMismoTenant() {
    TenantFixture a = newTenant("FanOutA");
    TenantFixture b = newTenant("FanOutB");
    String enabled = endpoint(a, "enabled", "order.created");
    endpoint(a, "disabled", "order.created");
    endpoint(a, "enabled", "order.paid");
    endpoint(b, "enabled", "order.created");

    Response response = postEvent(a, "k-1", BODY);
    postEvent(a, "k-1", BODY);

    String eventId = response.text("id");
    List<String> targets =
        jdbc.queryForList(
            "SELECT endpoint_id::text FROM deliveries WHERE event_id = ?::uuid",
            String.class,
            eventId);
    assertThat(targets).containsExactly(enabled);
    JsonNode deliveries = get("/v1/events/" + eventId, a.key()).json().get("deliveries");
    assertThat(deliveries.get("pending").asInt()).isEqualTo(1);
  }

  @Test
  void respondeProblemJsonConElRequestIdEnLosErroresDelFramework() {
    TenantFixture tenant = newTenant("Errores");

    Response response = get("/v1/no-existe", tenant.key(), "X-Request-Id", "req-123");

    assertThat(response.status()).isEqualTo(404);
    assertThat(response.header("Content-Type")).startsWith("application/problem+json");
    assertThat(response.text("request_id")).isEqualTo("req-123");
    assertThat(response.header("X-Request-Id")).isEqualTo("req-123");
    assertThat(response.text("type"))
        .isEqualTo(
            "https://github.com/Angelitot/chasqui/blob/main/docs/adr/0004-contrato-api.md#not-found");
    assertThat(send("DELETE", "/v1/events", tenant.key(), null, null).status()).isEqualTo(405);
  }

  @Test
  void noRegistraLaClaveNiElPayloadEnLosLogs(CapturedOutput output) {
    TenantFixture tenant = newTenant("Logs");
    String marker = "payload-confidencial-9f3a";

    postEvent(tenant, "k-1", "{\"type\":\"a.b\",\"data\":{\"nota\":\"" + marker + "\"}}");
    get("/v1/events", tenant.key());

    assertThat(output.getAll()).contains("Evento aceptado").doesNotContain(marker);
    assertThat(output.getAll()).doesNotContain(tenant.key());
  }

  /** Crea un endpoint suscrito a un tipo, directamente en la base (aún no hay API para ello). */
  private String endpoint(TenantFixture tenant, String status, String eventType) {
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO webhook_endpoints (tenant_id, id, url, status) VALUES (?::uuid, ?::uuid, ?,"
            + " ?)",
        tenant.id(),
        id,
        "https://example.com/" + id,
        status);
    jdbc.update(
        "INSERT INTO webhook_subscriptions (tenant_id, endpoint_id, event_type) VALUES (?::uuid,"
            + " ?::uuid, ?)",
        tenant.id(),
        id,
        eventType);
    return id;
  }
}
