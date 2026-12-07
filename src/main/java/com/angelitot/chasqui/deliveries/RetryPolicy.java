package com.angelitot.chasqui.deliveries;

import java.time.Duration;
import java.util.function.DoubleSupplier;

/**
 * Espera exponencial con jitter acotado (ADR 0003, D4): {@code min(tope, base × 2^(n-1)) × U(0,8;
 * 1,2)}, donde {@code n} es el número del intento fallido dentro del ciclo.
 */
record RetryPolicy(Duration base, Duration maxDelay, DoubleSupplier random) {

  static RetryPolicy from(WorkerProperties properties) {
    return new RetryPolicy(
        properties.retryBase(),
        properties.retryMaxDelay(),
        () -> java.util.concurrent.ThreadLocalRandom.current().nextDouble());
  }

  /** Espera antes del intento siguiente al número {@code failedAttempt} (1 = el primero). */
  Duration delayAfter(int failedAttempt) {
    long baseMillis = base.toMillis();
    long capMillis = maxDelay.toMillis();
    int exponent = Math.max(0, failedAttempt - 1);
    // Se corta antes de desbordar: con exponentes grandes manda el tope.
    long nominal = baseMillis << Math.min(exponent, 30);
    long ignored =
        exponent >= 62 || baseMillis > (capMillis >> exponent)
            ? capMillis
            : Math.min(capMillis, baseMillis << exponent);
    double jitter = 0.8 + 0.4 * random.getAsDouble();
    return Duration.ofMillis(Math.round(nominal * jitter));
  }
}
