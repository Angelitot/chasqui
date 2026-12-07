package com.angelitot.chasqui.events;

import com.angelitot.chasqui.api.ApiException;
import com.angelitot.chasqui.api.ApiTime;
import com.angelitot.chasqui.api.ErrorCode;
import com.angelitot.chasqui.api.FieldError;
import com.angelitot.chasqui.api.Ids;
import com.angelitot.chasqui.api.RequestBodies;
import com.angelitot.chasqui.api.Sha256;
import com.angelitot.chasqui.tenants.AuthenticatedTenant;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** API de eventos (ADR 0004): aceptar con idempotencia, consultar y listar con cursor. */
@RestController
@RequestMapping("/v1/events")
class EventController {

  static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
  static final String REPLAYED_HEADER = "Idempotency-Replayed";
  private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[\\x20-\\x7E]{1,255}");
  private static final Pattern EVENT_TYPE =
      Pattern.compile("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$");
  private static final int MAX_TYPE_LENGTH = 100;
  private static final int DEFAULT_LIMIT = 20;
  private static final int MAX_LIMIT = 1000;

  record EventBody(String id, String type, @JsonProperty("created_at") String createdAt) {}

  record DeliveryCounts(
      int pending,
      @JsonProperty("in_flight") int inFlight,
      int succeeded,
      int dead,
      int canceled) {}

  record EventDetailBody(
      String id,
      String type,
      @JsonProperty("created_at") String createdAt,
      JsonNode data,
      DeliveryCounts deliveries) {}

  record EventPage(List<EventBody> data, @JsonProperty("next_cursor") String nextCursor) {}

  private final EventService service;

  EventController(EventService service) {
    this.service = service;
  }

  @PostMapping
  ResponseEntity<EventBody> create(HttpServletRequest request) throws IOException {
    AuthenticatedTenant tenant = AuthenticatedTenant.of(request);
    RequestBodies.requireJson(request);
    String idempotencyKey = idempotencyKey(request);
    byte[] body = RequestBodies.read(request);
    JsonNode json = RequestBodies.parseObject(body);

    List<FieldError> errors = new ArrayList<>();
    RequestBodies.rejectUnknownFields(json, Set.of("type", "data"), errors);
    String type = RequestBodies.requiredText(json, "type", MAX_TYPE_LENGTH, errors);
    if (type != null && !EVENT_TYPE.matcher(type).matches()) {
      errors.add(new FieldError("type", "Formato inválido: use minúsculas separadas por puntos."));
    }
    JsonNode data = json.get("data");
    if (data == null || data.isNull()) {
      errors.add(new FieldError("data", "Es obligatorio."));
    } else if (!data.isObject()) {
      errors.add(new FieldError("data", "Debe ser un objeto JSON."));
    }
    RequestBodies.failIfAny(errors);

    EventService.Accepted accepted =
        service.accept(tenant.tenantId(), idempotencyKey, type, data.toString(), Sha256.of(body));
    EventRepository.EventSummary event = accepted.event();
    ResponseEntity.BodyBuilder response =
        ResponseEntity.status(HttpStatus.ACCEPTED).location(URI.create("/v1/events/" + event.id()));
    if (accepted.replayed()) {
      response.header(REPLAYED_HEADER, "true");
    }
    return response.body(toBody(event));
  }

  @GetMapping
  EventPage list(
      HttpServletRequest request,
      @RequestParam(name = "type", required = false) String type,
      @RequestParam(name = "limit", required = false) String limitText,
      @RequestParam(name = "cursor", required = false) String cursorText) {
    AuthenticatedTenant tenant = AuthenticatedTenant.of(request);
    if (type != null && (type.length() > MAX_TYPE_LENGTH || !EVENT_TYPE.matcher(type).matches())) {
      throw ApiException.invalid("type", "Formato inválido.");
    }
    int limit = parseLimit(limitText);
    UUID cursor = decodeCursor(cursorText);

    List<EventRepository.EventSummary> rows =
        service.list(tenant.tenantId(), type, cursor, limit + 1);
    boolean hasMore = rows.size() > limit;
    List<EventRepository.EventSummary> page = hasMore ? rows.subList(0, limit) : rows;
    String next = hasMore ? encodeCursor(page.get(page.size() - 1).id()) : null;
    return new EventPage(page.stream().map(EventController::toBody).toList(), next);
  }

  @GetMapping("/{eventId}")
  EventDetailBody get(@PathVariable("eventId") String eventId, HttpServletRequest request) {
    AuthenticatedTenant tenant = AuthenticatedTenant.of(request);
    UUID id = Ids.parseOrNotFound(eventId);
    EventRepository.EventDetail detail = service.get(tenant.tenantId(), id);
    Map<String, Integer> counts = service.deliveryCounts(tenant.tenantId(), id);
    EventRepository.EventSummary event = detail.summary();
    return new EventDetailBody(
        event.id().toString(),
        event.type(),
        ApiTime.format(event.createdAt()),
        RequestBodies.parseObject(detail.payload().getBytes(StandardCharsets.UTF_8)),
        new DeliveryCounts(
            counts.getOrDefault("pending", 0),
            counts.getOrDefault("in_flight", 0),
            counts.getOrDefault("succeeded", 0),
            counts.getOrDefault("dead", 0),
            counts.getOrDefault("canceled", 0)));
  }

  private static String idempotencyKey(HttpServletRequest request) {
    List<String> values = Collections.list(request.getHeaders(IDEMPOTENCY_HEADER));
    if (values.isEmpty()) {
      throw new ApiException(
          ErrorCode.IDEMPOTENCY_KEY_MISSING, "Falta el header " + IDEMPOTENCY_HEADER + ".");
    }
    if (values.size() > 1 || !IDEMPOTENCY_KEY.matcher(values.get(0)).matches()) {
      throw new ApiException(
          ErrorCode.IDEMPOTENCY_KEY_INVALID,
          IDEMPOTENCY_HEADER + " debe tener entre 1 y 255 caracteres ASCII visibles.");
    }
    return values.get(0);
  }

  private static int parseLimit(String text) {
    if (text == null) {
      return DEFAULT_LIMIT;
    }
    try {
      int limit = Integer.parseInt(text);
      if (limit >= 1 && limit <= MAX_LIMIT) {
        return limit;
      }
    } catch (NumberFormatException ignored) {
      // Se informa abajo, igual que un número fuera de rango.
    }
    throw ApiException.invalid("limit", "Debe ser un entero entre 1 y " + MAX_LIMIT + ".");
  }

  private static String encodeCursor(UUID lastId) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(lastId.toString().getBytes(StandardCharsets.US_ASCII));
  }

  private static UUID decodeCursor(String cursor) {
    if (cursor == null) {
      return null;
    }
    try {
      byte[] raw = Base64.getUrlDecoder().decode(cursor);
      return UUID.fromString(new String(raw, StandardCharsets.US_ASCII));
    } catch (IllegalArgumentException e) {
      throw ApiException.invalid("cursor", "Cursor inválido.");
    }
  }

  private static EventBody toBody(EventRepository.EventSummary event) {
    return new EventBody(event.id().toString(), event.type(), ApiTime.format(event.createdAt()));
  }
}
