package com.angelitot.chasqui.events;

import com.angelitot.chasqui.api.Ids;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;

/** Acceso a {@code events} y a las entregas que nacen de ellos. Toda consulta filtra por tenant. */
@Repository
class EventRepository {

  record EventSummary(UUID id, String type, Instant createdAt) {}

  record StoredEvent(EventSummary summary, byte[] requestHash) {}

  record EventDetail(EventSummary summary, String payload) {}

  private final NamedParameterJdbcTemplate jdbc;

  EventRepository(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Inserta el evento; devuelve su {@code created_at}, o vacío si la clave de idempotencia ya
   * existía (ADR 0002). No se captura {@code DuplicateKeyException}: en PostgreSQL abortaría la
   * transacción.
   */
  Optional<Instant> insertIfAbsent(
      UUID tenantId,
      UUID id,
      String type,
      String payload,
      String idempotencyKey,
      byte[] requestHash) {
    return jdbc
        .query(
            """
            INSERT INTO events (tenant_id, id, event_type, payload, idempotency_key, request_hash)
            VALUES (:tenant_id, :id, :type, CAST(:payload AS jsonb), :idempotency_key, :request_hash)
            ON CONFLICT ON CONSTRAINT uq_events_tenant_idempotency_key DO UPDATE SET request_hash = events.request_hash
            RETURNING created_at
            """,
            new MapSqlParameterSource("tenant_id", tenantId)
                .addValue("id", id)
                .addValue("type", type)
                .addValue("payload", payload)
                .addValue("idempotency_key", idempotencyKey)
                .addValue("request_hash", requestHash),
            (rs, i) -> rs.getTimestamp("created_at").toInstant())
        .stream()
        .findFirst();
  }

  Optional<StoredEvent> findByIdempotencyKey(UUID tenantId, String idempotencyKey) {
    return jdbc
        .query(
            """
            SELECT id, event_type, created_at, request_hash
            FROM events WHERE tenant_id = :tenant_id AND idempotency_key = :idempotency_key
            """,
            new MapSqlParameterSource("tenant_id", tenantId)
                .addValue("idempotency_key", idempotencyKey),
            (rs, i) ->
                new StoredEvent(
                    new EventSummary(
                        rs.getObject("id", UUID.class),
                        rs.getString("event_type"),
                        rs.getTimestamp("created_at").toInstant()),
                    rs.getBytes("request_hash")))
        .stream()
        .findFirst();
  }

  Optional<EventDetail> findById(UUID tenantId, UUID id) {
    return jdbc
        .query(
            """
            SELECT id, event_type, created_at, payload::text AS payload
            FROM events WHERE id = :id
            """,
            new MapSqlParameterSource("tenant_id", tenantId).addValue("id", id),
            (rs, i) ->
                new EventDetail(
                    new EventSummary(
                        rs.getObject("id", UUID.class),
                        rs.getString("event_type"),
                        rs.getTimestamp("created_at").toInstant()),
                    rs.getString("payload")))
        .stream()
        .findFirst();
  }

  /** Del más nuevo al más viejo; {@code cursor} es el último id visto (excluido). */
  List<EventSummary> list(UUID tenantId, String type, UUID cursor, int limit) {
    StringBuilder sql =
        new StringBuilder(
            "SELECT id, event_type, created_at FROM events WHERE tenant_id = :tenant_id");
    MapSqlParameterSource params = new MapSqlParameterSource("tenant_id", tenantId);
    if (type != null) {
      sql.append(" AND event_type = :type");
      params.addValue("type", type);
    }
    if (cursor != null) {
      sql.append(" AND id < :cursor");
      params.addValue("cursor", cursor);
    }
    sql.append(" ORDER BY id ASC LIMIT :limit");
    params.addValue("limit", limit);
    return jdbc.query(
        sql.toString(),
        params,
        (rs, i) ->
            new EventSummary(
                rs.getObject("id", UUID.class),
                rs.getString("event_type"),
                rs.getTimestamp("created_at").toInstant()));
  }

  /** Endpoints habilitados y suscritos al tipo (fan-out). */
  List<UUID> subscribedEndpoints(UUID tenantId, String eventType) {
    return jdbc.query(
        """
        SELECT s.endpoint_id
        FROM webhook_subscriptions s
        JOIN webhook_endpoints e ON e.tenant_id = s.tenant_id AND e.id = s.endpoint_id
        WHERE s.tenant_id = :tenant_id AND s.event_type = :type AND e.status = 'enabled'
        ORDER BY s.endpoint_id
        """,
        new MapSqlParameterSource("tenant_id", tenantId).addValue("type", eventType),
        (rs, i) -> rs.getObject("endpoint_id", UUID.class));
  }

  /** Una entrega pendiente por endpoint; los ids UUIDv7 los genera la aplicación. */
  void insertDeliveries(UUID tenantId, UUID eventId, List<UUID> endpointIds) {
    SqlParameterSource[] batch =
        endpointIds.stream()
            .map(
                endpointId ->
                    new MapSqlParameterSource("tenant_id", tenantId)
                        .addValue("id", Ids.newId())
                        .addValue("event_id", eventId)
                        .addValue("endpoint_id", endpointId))
            .toArray(SqlParameterSource[]::new);
    jdbc.batchUpdate(
        """
        INSERT INTO deliveries (tenant_id, id, event_id, endpoint_id)
        VALUES (:tenant_id, :id, :event_id, :endpoint_id)
        """,
        batch);
  }

  /** Conteo de entregas del evento por estado; solo aparecen los estados con filas. */
  Map<String, Integer> deliveryCounts(UUID tenantId, UUID eventId) {
    Map<String, Integer> counts = new LinkedHashMap<>();
    jdbc.query(
        """
        SELECT status, count(*) AS total FROM deliveries
        WHERE tenant_id = :tenant_id AND event_id = :event_id GROUP BY status
        """,
        new MapSqlParameterSource("tenant_id", tenantId).addValue("event_id", eventId),
        rs -> {
          counts.put(rs.getString("status"), rs.getInt("total"));
        });
    return counts;
  }
}
