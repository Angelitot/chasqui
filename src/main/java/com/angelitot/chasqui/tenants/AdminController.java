package com.angelitot.chasqui.tenants;

import com.angelitot.chasqui.api.ApiTime;
import com.angelitot.chasqui.api.FieldError;
import com.angelitot.chasqui.api.Ids;
import com.angelitot.chasqui.api.RequestBodies;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Administración: alta de tenants y emisión de claves. Se autentica con la clave admin. */
@RestController
@RequestMapping("/v1/admin")
class AdminController {

  record TenantBody(
      String id, String name, String status, @JsonProperty("created_at") String createdAt) {}

  record ApiKeyBody(
      String id,
      String name,
      String key,
      @JsonProperty("key_hint") String keyHint,
      @JsonProperty("created_at") String createdAt) {}

  record CreatedTenantResponse(TenantBody tenant, @JsonProperty("api_key") ApiKeyBody apiKey) {}

  record IssuedKeyResponse(@JsonProperty("api_key") ApiKeyBody apiKey) {}

  private final TenantService service;

  AdminController(TenantService service) {
    this.service = service;
  }

  @PostMapping("/tenants")
  ResponseEntity<CreatedTenantResponse> createTenant(HttpServletRequest request)
      throws IOException {
    String name = readName(request, 200);
    TenantService.CreatedTenant created = service.createTenant(name);
    TenantService.TenantView tenant = created.tenant();
    CreatedTenantResponse body =
        new CreatedTenantResponse(
            new TenantBody(
                tenant.id().toString(),
                tenant.name(),
                tenant.status(),
                ApiTime.format(tenant.createdAt())),
            toBody(created.apiKey()));
    return secret(HttpStatus.CREATED, body);
  }

  @PostMapping("/tenants/{tenantId}/api-keys")
  ResponseEntity<IssuedKeyResponse> issueKey(
      @PathVariable("tenantId") String tenantId, HttpServletRequest request) throws IOException {
    var id = Ids.parseOrNotFound(tenantId);
    String name = readName(request, 100);
    return secret(HttpStatus.CREATED, new IssuedKeyResponse(toBody(service.issueKey(id, name))));
  }

  private static String readName(HttpServletRequest request, int maxLength) throws IOException {
    RequestBodies.requireJson(request);
    JsonNode body = RequestBodies.parseObject(RequestBodies.read(request));
    List<FieldError> errors = new ArrayList<>();
    RequestBodies.rejectUnknownFields(body, Set.of("name"), errors);
    String name = RequestBodies.requiredText(body, "name", maxLength, errors);
    RequestBodies.failIfAny(errors);
    return name;
  }

  private static ApiKeyBody toBody(TenantService.IssuedKey key) {
    return new ApiKeyBody(
        key.id().toString(), key.name(), key.key(), key.keyHint(), ApiTime.format(key.createdAt()));
  }

  /** La clave en claro se muestra una sola vez: la respuesta no debe guardarse en cachés. */
  private static <T> ResponseEntity<T> secret(HttpStatus status, T body) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
  }
}
