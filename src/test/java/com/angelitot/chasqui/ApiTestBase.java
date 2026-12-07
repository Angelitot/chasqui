package com.angelitot.chasqui;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base de las pruebas de la API: servidor HTTP real, PostgreSQL embebido y clave de administración
 * conocida. Todas las subclases comparten un único contexto de Spring.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "chasqui.admin-key=" + ApiTestBase.ADMIN_KEY)
public abstract class ApiTestBase {

  /** Solo para pruebas; la aplicación real la recibe por CHASQUI_ADMIN_KEY. */
  public static final String ADMIN_KEY = "clave-admin-de-pruebas-0123456789-abcdefghij";

  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @DynamicPropertySource
  static void postgres(DynamicPropertyRegistry registry) {
    EmbeddedPostgresSupport.register(registry);
  }

  @LocalServerPort protected int port;

  @Autowired protected JdbcTemplate jdbc;

  /** Respuesta HTTP ya leída. */
  public record Response(int status, HttpHeaders headers, String body) {

    public String header(String name) {
      return headers.firstValue(name).orElse(null);
    }

    public JsonNode json() {
      return parse(body);
    }

    /** Valor de texto de un campo de primer nivel. */
    public String text(String field) {
      return json().get(field).asText();
    }
  }

  /** Tenant creado por la API de administración, con su primera clave en claro. */
  public record TenantFixture(String id, String key) {}

  public static JsonNode parse(String body) {
    try {
      return JSON.readTree(body);
    } catch (JacksonException e) {
      throw new AssertionError("Respuesta que no es JSON: " + body, e);
    }
  }

  protected Response get(String path, String token, String... headers) {
    return send("GET", path, token, null, null, headers);
  }

  /** POST con {@code Content-Type: application/json}. */
  protected Response postJson(String path, String token, String body, String... headers) {
    return send(
        "POST", path, token, "application/json", body.getBytes(StandardCharsets.UTF_8), headers);
  }

  /** Petición con control total de método, cuerpo y tipo de contenido; headers como pares. */
  protected Response send(
      String method,
      String path,
      String token,
      String contentType,
      byte[] body,
      String... headers) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(body));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    if (contentType != null) {
      builder.header("Content-Type", contentType);
    }
    for (int i = 0; i + 1 < headers.length; i += 2) {
      builder.header(headers[i], headers[i + 1]);
    }
    try {
      HttpResponse<String> response =
          HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      return new Response(response.statusCode(), response.headers(), response.body());
    } catch (IOException e) {
      throw new AssertionError("Fallo de red en " + method + " " + path, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrumpido en " + method + " " + path, e);
    }
  }

  /** Crea un tenant nuevo (cada prueba usa el suyo para no depender de las demás). */
  protected TenantFixture newTenant(String name) {
    Response response = postJson("/v1/admin/tenants", ADMIN_KEY, "{\"name\":\"" + name + "\"}");
    if (response.status() != 201) {
      throw new AssertionError(
          "No se pudo crear el tenant: " + response.status() + " " + response.body());
    }
    JsonNode json = response.json();
    return new TenantFixture(
        json.get("tenant").get("id").asText(), json.get("api_key").get("key").asText());
  }
}
