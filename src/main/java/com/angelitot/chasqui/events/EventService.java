package com.angelitot.chasqui.events;

import com.angelitot.chasqui.api.ApiException;
import com.angelitot.chasqui.api.ErrorCode;
import com.angelitot.chasqui.api.Ids;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Aceptación idempotente de eventos (ADR 0003) con su fan-out de entregas (ADR 0002). */
@Service
class EventService {

  private static final Logger log = LoggerFactory.getLogger(EventService.class);

  /** Resultado de aceptar un evento; {@code replayed} indica que ya existía. */
  record Accepted(EventRepository.EventSummary event, boolean replayed) {}

  private final EventRepository repository;

  EventService(EventRepository repository) {
    this.repository = repository;
  }

  /**
   * Una sola transacción: el evento y sus entregas se crean juntos o no se crea nada. Si la clave
   * de idempotencia ya existe, se compara la huella del cuerpo: igual repite la respuesta, distinta
   * es 422.
   */
  @Transactional
  Accepted accept(
      UUID tenantId, String idempotencyKey, String type, String payload, byte[] requestHash) {
    UUID id = Ids.newId();
    Optional<Instant> created =
        repository.insertIfAbsent(tenantId, id, type, payload, idempotencyKey, requestHash);
    if (created.isPresent()) {
      List<UUID> endpoints = repository.subscribedEndpoints(tenantId, type);
      if (!endpoints.isEmpty()) {
        repository.insertDeliveries(tenantId, id, endpoints);
      }
      log.info(
          "Evento aceptado: tenantId={} eventId={} type={} deliveries={}",
          tenantId,
          id,
          type,
          endpoints.size());
      return new Accepted(new EventRepository.EventSummary(id, type, created.get()), false);
    }
    EventRepository.StoredEvent existing =
        repository
            .findByIdempotencyKey(tenantId, idempotencyKey)
            .orElseThrow(() -> new IllegalStateException("Conflicto de clave sin fila existente"));
    if (!MessageDigest.isEqual(existing.requestHash(), requestHash)) {
      throw new ApiException(
          ErrorCode.IDEMPOTENCY_KEY_REUSED, "La clave ya se usó con un cuerpo distinto.");
    }
    return new Accepted(existing.summary(), true);
  }

  @Transactional(readOnly = true)
  EventRepository.EventDetail get(UUID tenantId, UUID id) {
    return repository.findById(tenantId, id).orElseThrow(ApiException::notFound);
  }

  @Transactional(readOnly = true)
  Map<String, Integer> deliveryCounts(UUID tenantId, UUID id) {
    return repository.deliveryCounts(tenantId, id);
  }

  @Transactional(readOnly = true)
  List<EventRepository.EventSummary> list(UUID tenantId, String type, UUID cursor, int limit) {
    return repository.list(tenantId, type, cursor, limit);
  }
}
