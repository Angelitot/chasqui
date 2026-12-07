package com.angelitot.chasqui.deliveries;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;

/** Métricas mínimas de la cola (ADR 0006, Consecuencias). */
final class WorkerMetrics {

  private final MeterRegistry registry;
  private final Counter claimed;
  private final Counter fencingDiscarded;
  private final Counter swept;
  private final Timer attemptDuration;

  WorkerMetrics(MeterRegistry registry) {
    this.registry = registry;
    this.claimed =
        Counter.builder("chasqui.deliveries.claimed")
            .description("Entregas reclamadas por los workers")
            .register(registry);
    this.fencingDiscarded =
        Counter.builder("chasqui.deliveries.fencing.discarded")
            .description("Resultados de fallo descartados porque el lease ya era de otro worker")
            .register(registry);
    this.swept =
        Counter.builder("chasqui.deliveries.swept")
            .description("Entregas que pasaron a dead por lease vencido sin presupuesto")
            .register(registry);
    this.attemptDuration =
        Timer.builder("chasqui.deliveries.attempt.duration")
            .description("Duración de los intentos de envío")
            .register(registry);
  }

  void claimed(int count) {
    claimed.increment(count);
  }

  void swept(int count) {
    swept.increment(count);
  }

  void fencingDiscarded() {
    fencingDiscarded.increment();
  }

  void attempt(String outcome, Duration duration) {
    Counter.builder("chasqui.deliveries.attempts")
        .description("Intentos de envío por resultado")
        .tag("outcome", outcome)
        .register(registry)
        .increment();
    attemptDuration.record(duration);
  }
}
