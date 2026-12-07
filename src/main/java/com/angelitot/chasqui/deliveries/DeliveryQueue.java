package com.angelitot.chasqui.deliveries;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * La cola de entregas sobre PostgreSQL, con el SQL del ADR 0006. Cada método es una transacción
 * corta: ninguna queda abierta durante el envío HTTP (invariante 1). Los leases y las esperas se
 * calculan con el reloj de PostgreSQL, {@code now()}, nunca con el de la JVM (invariante 3).
 */
public class DeliveryQueue {

  /** Paso 1: entregas con lease vencido y sin presupuesto pasan a {@code dead}. */
  private static final String SWEEP =
      """
      WITH exhausted AS (
          UPDATE deliveries
          SET status = 'dead', dead_reason = 'attempts_exhausted', completed_at = now(),
              updated_at = now()
          WHERE status = 'in_flight' AND available_at <= now()
            AND cycle_attempt_count >= :max_attempts
          RETURNING tenant_id, id, attempt_count
      ), expired AS (
          UPDATE delivery_attempts a
          SET outcome = 'lease_expired', finished_at = now()
          FROM exhausted e
          WHERE a.tenant_id = e.tenant_id AND a.delivery_id = e.id
            AND a.attempt_number = e.attempt_count AND a.outcome = 'in_progress'
      )
      SELECT count(*) FROM exhausted
      """;

  /** Paso 2: reclamo. {@code SKIP LOCKED} evita esperar filas que otro worker está tomando. */
  private static final String CLAIM =
      """
      WITH claimable AS (
          SELECT tenant_id, id, status
          FROM deliveries
          WHERE status IN ('pending', 'in_flight')
            AND available_at <= now()
            AND cycle_attempt_count < :max_attempts
          ORDER BY available_at
          LIMIT :limit
          FOR UPDATE SKIP LOCKED
      )
      UPDATE deliveries d
      SET status = 'in_flight',
          available_at = now() + make_interval(secs => CAST(:lease_seconds AS double precision) / 10),
          attempt_count = d.attempt_count + 1,
          cycle_attempt_count = d.cycle_attempt_count + 1,
          last_attempt_at = now(),
          updated_at = now()
      FROM claimable c
      WHERE d.tenant_id = c.tenant_id AND d.id = c.id
      RETURNING d.tenant_id, d.id, d.event_id, d.endpoint_id, d.attempt_count,
                d.cycle_attempt_count, c.status AS previous_status
      """;

  private static final String EXPIRE_PREVIOUS_ATTEMPT =
      """
      UPDATE delivery_attempts SET outcome = 'lease_expired', finished_at = now()
      WHERE tenant_id = :tenant_id AND delivery_id = :delivery_id
        AND attempt_number = :attempt_number AND outcome = 'in_progress'
      """;

  private static final String INSERT_ATTEMPT =
      """
      INSERT INTO delivery_attempts (tenant_id, delivery_id, attempt_number)
      VALUES (:tenant_id, :delivery_id, :attempt_number)
      """;

  private static final String LOAD_CONTEXT =
      """
      SELECT e.event_type, e.created_at, e.payload::text AS payload, w.url, w.status
      FROM events e
      JOIN webhook_endpoints w ON w.tenant_id = e.tenant_id AND w.id = :endpoint_id
      WHERE e.tenant_id = :tenant_id AND e.id = :event_id
      """;

  /** Paso 4: se completa el intento propio, aunque el lease haya vencido. */
  private static final String FINISH_ATTEMPT =
      """
      UPDATE delivery_attempts
      SET outcome = :outcome, finished_at = now(), destination_ip = CAST(:ip AS inet),
          response_status = :response_status, response_body_excerpt = :excerpt,
          error_kind = :error_kind, error_detail = :error_detail, duration_ms = :duration_ms
      WHERE tenant_id = :tenant_id AND delivery_id = :delivery_id
        AND attempt_number = :attempt_number AND outcome IN ('in_progress', 'lease_expired')
      """;

  /** Un éxito gana siempre, aunque otro worker ya haya reclamado la entrega. */
  private static final String MARK_SUCCEEDED =
      """
      UPDATE deliveries
      SET status = 'succeeded', dead_reason = NULL, completed_at = now(), updated_at = now()
      WHERE tenant_id = :tenant_id AND id = :delivery_id
        AND status IN ('pending', 'in_flight', 'dead')
      """;

  /** Un fallo solo se aplica si este worker sigue siendo el dueño del lease (fencing). */
  private static final String APPLY_FAILURE =
      """
      UPDATE deliveries
      SET status = :next_status,
          available_at = now() + make_interval(secs => CAST(:delay_seconds AS double precision)),
          dead_reason = :dead_reason,
          completed_at = CASE WHEN :next_status <> 'pending' THEN now() END,
          updated_at = now()
      WHERE tenant_id = :tenant_id AND id = :delivery_id
        AND status = 'in_flight' AND attempt_count = :attempt_number
      """;

  private static final int MAX_EXCERPT = 1024;
  private static final int MAX_DETAIL = 1000;

  /** Datos que el envío necesita leer del evento y del endpoint. */
  record JobContext(
      String eventType,
      Instant eventCreatedAt,
      String payloadJson,
      String endpointUrl,
      String endpointStatus) {}

  /** Fila del historial que deja un intento terminado. */
  record FinishedAttempt(
      String outcome,
      Integer responseStatus,
      String destinationIp,
      String responseBodyExcerpt,
      String errorKind,
      String errorDetail,
      long durationMs) {}

  /** Qué le pasa a la entrega después del intento. */
  record Transition(String nextStatus, Duration delay, String deadReason) {

    static final Transition SUCCEEDED = new Transition("succeeded", Duration.ZERO, null);
    static final Transition CANCELED = new Transition("canceled", Duration.ZERO, null);

    boolean isSuccess() {
      return "succeeded".equals(nextStatus);
    }

    static Transition retryAfter(Duration delay) {
      return new Transition("pending", delay, null);
    }

    static Transition dead(String reason) {
      return new Transition("dead", Duration.ZERO, reason);
    }
  }

  private final NamedParameterJdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public DeliveryQueue(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(transactions);
  }

  /** Devuelve cuántas entregas pasaron a {@code dead} por agotar el presupuesto. */
  int sweepExhausted(int maxAttempts) {
    Integer swept =
        tx.execute(
            status ->
                jdbc.queryForObject(
                    SWEEP, new MapSqlParameterSource("max_attempts", maxAttempts), Integer.class));
    return swept == null ? 0 : swept;
  }

  /**
   * Reclama hasta {@code limit} entregas disponibles y abre su intento. Si una venía de un lease
   * vencido, su intento anterior queda como {@code lease_expired}.
   */
  List<ClaimedDelivery> claim(int limit, Duration lease, int maxAttempts) {
    if (limit <= 0) {
      return List.of();
    }
    MapSqlParameterSource params =
        new MapSqlParameterSource("max_attempts", maxAttempts)
            .addValue("limit", limit)
            .addValue("lease_seconds", lease.toMillis() / 1000.0);
    return Objects.requireNonNull(
        tx.execute(
            status -> {
              List<ClaimRow> rows = jdbc.query(CLAIM, params, (rs, i) -> claimRow(rs));
              SqlParameterSource[] expired =
                  rows.stream()
                      .filter(row -> "in_flight".equals(row.previousStatus()))
                      .map(row -> attemptKey(row.delivery(), row.delivery().attemptNumber() - 1))
                      .toArray(SqlParameterSource[]::new);
              if (expired.length > 0) {
                jdbc.batchUpdate(EXPIRE_PREVIOUS_ATTEMPT, expired);
              }
              SqlParameterSource[] attempts =
                  rows.stream()
                      .map(row -> attemptKey(row.delivery(), row.delivery().attemptNumber()))
                      .toArray(SqlParameterSource[]::new);
              if (attempts.length > 0) {
                jdbc.batchUpdate(INSERT_ATTEMPT, attempts);
              }
              return rows.stream().map(ClaimRow::delivery).toList();
            }));
  }

  JobContext loadContext(ClaimedDelivery delivery) {
    return jdbc.queryForObject(
        LOAD_CONTEXT,
        new MapSqlParameterSource("tenant_id", delivery.tenantId())
            .addValue("event_id", delivery.eventId())
            .addValue("endpoint_id", delivery.endpointId()),
        (rs, i) ->
            new JobContext(
                rs.getString("event_type"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getString("payload"),
                rs.getString("url"),
                rs.getString("status")));
  }

  /**
   * Guarda el intento y aplica la transición, en una transacción. Devuelve {@code false} si la
   * entrega no cambió: un fallo cuyo lease ya es de otro worker (fencing), o un éxito sobre una
   * entrega cancelada o ya exitosa.
   */
  boolean complete(ClaimedDelivery delivery, FinishedAttempt attempt, Transition transition) {
    MapSqlParameterSource attemptParams =
        attemptKey(delivery, delivery.attemptNumber())
            .addValue("outcome", attempt.outcome())
            .addValue("ip", attempt.destinationIp(), Types.VARCHAR)
            .addValue("response_status", attempt.responseStatus(), Types.SMALLINT)
            .addValue(
                "excerpt", truncate(attempt.responseBodyExcerpt(), MAX_EXCERPT), Types.VARCHAR)
            .addValue("error_kind", attempt.errorKind(), Types.VARCHAR)
            .addValue("error_detail", truncate(attempt.errorDetail(), MAX_DETAIL), Types.VARCHAR)
            .addValue("duration_ms", (int) Math.min(Integer.MAX_VALUE, attempt.durationMs()));
    Boolean applied =
        tx.execute(
            status -> {
              jdbc.update(FINISH_ATTEMPT, attemptParams);
              if (transition.isSuccess()) {
                return jdbc.update(MARK_SUCCEEDED, attemptKey(delivery, delivery.attemptNumber()))
                    == 1;
              }
              MapSqlParameterSource failure =
                  attemptKey(delivery, delivery.attemptNumber())
                      .addValue("next_status", transition.nextStatus())
                      .addValue("delay_seconds", transition.delay().toMillis() / 1000.0)
                      .addValue("dead_reason", transition.deadReason(), Types.VARCHAR);
              return jdbc.update(APPLY_FAILURE, failure) == 1;
            });
    return Boolean.TRUE.equals(applied);
  }

  private static MapSqlParameterSource attemptKey(ClaimedDelivery delivery, int attemptNumber) {
    return new MapSqlParameterSource("tenant_id", delivery.tenantId())
        .addValue("delivery_id", delivery.id())
        .addValue("attempt_number", attemptNumber);
  }

  private static String truncate(String text, int max) {
    return text == null || text.length() <= max ? text : text.substring(0, max);
  }

  private record ClaimRow(ClaimedDelivery delivery, String previousStatus) {}

  private static ClaimRow claimRow(ResultSet rs) throws SQLException {
    return new ClaimRow(
        new ClaimedDelivery(
            rs.getObject("tenant_id", UUID.class),
            rs.getObject("id", UUID.class),
            rs.getObject("event_id", UUID.class),
            rs.getObject("endpoint_id", UUID.class),
            rs.getInt("attempt_count"),
            rs.getInt("cycle_attempt_count")),
        rs.getString("previous_status"));
  }
}
