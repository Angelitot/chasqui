package com.angelitot.chasqui;

import static org.assertj.core.api.Assertions.assertThat;

import com.angelitot.chasqui.observability.CorrelationIdFilter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Arranque real: servidor HTTP, PostgreSQL embebido y Flyway. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "management.prometheus.metrics.export.enabled=true",
      // Como en el perfil dev: ni así debe /healthz mostrar detalles.
      "management.endpoint.health.show-details=always"
    })
@ExtendWith(OutputCaptureExtension.class)
class ArranqueTests {

  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @DynamicPropertySource
  static void postgres(DynamicPropertyRegistry registry) {
    EmbeddedPostgresSupport.register(registry);
  }

  @LocalServerPort int port;

  @LocalManagementPort int managementPort;

  @Autowired JdbcTemplate jdbc;

  @Test
  void healthPublicoRespondeSoloElEstado() throws Exception {
    HttpResponse<String> response = get("/healthz", null);

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
  }

  @Test
  void healthDeActuatorSoloRespondePorElPuertoDeGestion() throws Exception {
    assertThat(get("/actuator/health", null).statusCode()).isEqualTo(404);
    assertThat(getGestion("/actuator/health").statusCode()).isEqualTo(200);
  }

  @Test
  void laSondaPublicaNoSeRegistraEnLosLogs(CapturedOutput output) throws Exception {
    get("/healthz", "sonda-1");

    assertThat(output.getAll()).doesNotContain("GET /healthz");
  }

  @Test
  void flywayAplicaLaMigracionV1() {
    Integer aplicadas =
        jdbc.queryForObject(
            "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success",
            Integer.class);

    assertThat(aplicadas).isEqualTo(1);
  }

  @Test
  void prometheusSoloRespondePorElPuertoDeGestion() throws Exception {
    assertThat(get("/actuator/prometheus", null).statusCode()).isEqualTo(404);

    HttpResponse<String> response = getGestion("/actuator/prometheus");
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("jvm_memory_used_bytes");
  }

  @Test
  void reutilizaElXRequestIdRecibidoYLoPonePorEnLosLogs(CapturedOutput output) throws Exception {
    HttpResponse<String> response = get("/no-existe", "abc-123");

    assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER)).contains("abc-123");
    assertThat(output.getAll()).contains("\"correlationId\":\"abc-123\"");
  }

  @Test
  void generaUnIdSiNoLlegaXRequestId() throws Exception {
    HttpResponse<String> response = get("/healthz", null);

    assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER))
        .hasValueSatisfying(id -> assertThat(id).matches("[0-9a-f-]{36}"));
  }

  @Test
  void descartaUnXRequestIdConCaracteresPeligrosos() throws Exception {
    HttpResponse<String> response = get("/healthz", "mal\"id{x}");

    assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER))
        .hasValueSatisfying(id -> assertThat(id).matches("[0-9a-f-]{36}"));
  }

  private HttpResponse<String> get(String path, String requestId) throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    if (requestId != null) {
      builder.header(CorrelationIdFilter.HEADER, requestId);
    }
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> getGestion(String path) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).build();
    return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
