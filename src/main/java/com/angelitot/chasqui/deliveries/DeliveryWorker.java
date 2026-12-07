package com.angelitot.chasqui.deliveries;

import com.angelitot.chasqui.deliveries.DeliveryQueue.FinishedAttempt;
import com.angelitot.chasqui.deliveries.DeliveryQueue.JobContext;
import com.angelitot.chasqui.deliveries.DeliveryQueue.Transition;
import com.angelitot.chasqui.observability.CorrelationIdFilter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;

/**
 * Procesa una entrega reclamada: pasos 3 y 4 del ciclo del ADR 0006. Lee el evento y el endpoint,
 * envía sin transacción abierta y guarda el resultado con fencing. Nunca registra el payload.
 */
final class DeliveryWorker {

  private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);
  private static final Duration FIRST_SAVE_RETRY = Duration.ofMillis(200);
  private static final Duration MAX_SAVE_RETRY = Duration.ofSeconds(5);

  private final DeliveryQueue queue;
  private final DeliverySender sender;
  private final RetryPolicy retryPolicy;
  private final WorkerProperties properties;
  private final Clock clock;
  private final WorkerMetrics metrics;

  DeliveryWorker(
      DeliveryQueue queue,
      DeliverySender sender,
      RetryPolicy retryPolicy,
      WorkerProperties properties,
      Clock clock,
      WorkerMetrics metrics) {
    this.queue = queue;
    this.sender = sender;
    this.retryPolicy = retryPolicy;
    this.properties = properties;
    this.clock = clock;
    this.metrics = metrics;
  }

  /**
   * {@code claimedAt} se toma antes del reclamo: el lease vence, como pronto, en {@code claimedAt +
   * lease}, y hasta ahí tiene sentido reintentar el guardado.
   */
  void process(ClaimedDelivery delivery, Instant claimedAt) {
    // En los logs de los workers, el correlationId es el id de la entrega (ARCHITECTURE.md).
    MDC.put(CorrelationIdFilter.MDC_KEY, delivery.id().toString());
    MDC.put("tenantId", delivery.tenantId().toString());
    try {
      Instant start = clock.instant();
      Outcome outcome;
      try {
        outcome = attempt(delivery);
      } catch (InterruptedException e) {
        // Apagado forzado: no se registra nada; el vencimiento del lease la recupera.
        Thread.currentThread().interrupt();
        log.warn("Envío interrumpido; la entrega se recupera al vencer el lease");
        return;
      } catch (RuntimeException e) {
        log.error("Error inesperado en el intento {}", delivery.attemptNumber(), e);
        outcome =
            decide(
                delivery,
                SendResult.retryable(null, null, "Error interno: " + e.getClass().getSimpleName()));
      }
      Duration duration = Duration.between(start, clock.instant());
      metrics.attempt(outcome.attempt().outcome(), duration);
      FinishedAttempt finished = withDuration(outcome.attempt(), duration);
      save(delivery, finished, outcome.transition(), claimedAt.plus(properties.lease()));
    } finally {
      MDC.remove(CorrelationIdFilter.MDC_KEY);
      MDC.remove("tenantId");
    }
  }

  private Outcome attempt(ClaimedDelivery delivery) throws InterruptedException {
    JobContext context = queue.loadContext(delivery);
    switch (context.endpointStatus()) {
      case "disabled" -> {
        return new Outcome(
            notSent("endpoint_disabled", "El endpoint está deshabilitado."),
            Transition.dead("endpoint_disabled"));
      }
      case "deleted" -> {
        return new Outcome(
            notSent("endpoint_deleted", "El endpoint fue eliminado."), Transition.CANCELED);
      }
      default -> {
        OutgoingWebhook webhook =
            new OutgoingWebhook(
                delivery.tenantId(),
                delivery.id(),
                delivery.attemptNumber(),
                context.endpointUrl(),
                delivery.eventId(),
                context.eventType(),
                context.eventCreatedAt(),
                context.payloadJson());
        return decide(delivery, sender.send(webhook));
      }
    }
  }

  /** Clasificación del ADR 0003 llevada a la transición de la entrega. */
  private Outcome decide(ClaimedDelivery delivery, SendResult result) {
    return switch (result.outcome()) {
      case SUCCEEDED -> new Outcome(attemptRow("succeeded", result), Transition.SUCCEEDED);
      case PERMANENT_FAILURE ->
          new Outcome(
              attemptRow("permanent_failure", result), Transition.dead("permanent_failure"));
      case RETRYABLE_FAILURE ->
          new Outcome(
              attemptRow("retryable_failure", result),
              delivery.cycleAttemptNumber() >= properties.maxAttempts()
                  ? Transition.dead("attempts_exhausted")
                  : Transition.retryAfter(retryPolicy.delayAfter(delivery.cycleAttemptNumber())));
    };
  }

  /**
   * Si PostgreSQL no responde, reintenta guardar con esperas cortas mientras quede lease. Si no
   * puede, el lease vence y la entrega se reintenta (ADR 0006, Escenarios de fallo).
   */
  private void save(
      ClaimedDelivery delivery, FinishedAttempt attempt, Transition transition, Instant leaseEnd) {
    Duration wait = FIRST_SAVE_RETRY;
    while (true) {
      try {
        boolean applied = queue.complete(delivery, attempt, transition);
        report(delivery, transition, applied);
        return;
      } catch (TransientDataAccessException
          | RecoverableDataAccessException
          | DataAccessResourceFailureException e) {
        if (clock.instant().plus(wait).isAfter(leaseEnd)) {
          log.warn(
              "No se pudo guardar el intento {}; lo recupera el lease",
              delivery.attemptNumber(),
              e);
          return;
        }
        try {
          Thread.sleep(wait);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
        wait =
            wait.multipliedBy(2).compareTo(MAX_SAVE_RETRY) > 0
                ? MAX_SAVE_RETRY
                : wait.multipliedBy(2);
      }
    }
  }

  private void report(ClaimedDelivery delivery, Transition transition, boolean applied) {
    if (applied) {
      if ("dead".equals(transition.nextStatus())) {
        log.info("Entrega en dead: {}", transition.deadReason());
      } else {
        log.debug("Intento {} -> {}", delivery.attemptNumber(), transition.nextStatus());
      }
    } else if (!transition.isSuccess()) {
      metrics.fencingDiscarded();
      log.warn(
          "Resultado del intento {} descartado: el lease ya no es de este worker",
          delivery.attemptNumber());
    }
  }

  private static FinishedAttempt attemptRow(String outcome, SendResult result) {
    return new FinishedAttempt(
        outcome,
        result.responseStatus(),
        result.destinationIp(),
        result.responseBodyExcerpt(),
        result.errorKind(),
        result.errorDetail(),
        0);
  }

  private static FinishedAttempt notSent(String errorKind, String detail) {
    return new FinishedAttempt("not_sent", null, null, null, errorKind, detail, 0);
  }

  private static FinishedAttempt withDuration(FinishedAttempt attempt, Duration duration) {
    return new FinishedAttempt(
        attempt.outcome(),
        attempt.responseStatus(),
        attempt.destinationIp(),
        attempt.responseBodyExcerpt(),
        attempt.errorKind(),
        attempt.errorDetail(),
        duration.toMillis());
  }

  private record Outcome(FinishedAttempt attempt, Transition transition) {}
}
