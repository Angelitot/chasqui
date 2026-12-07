package com.angelitot.chasqui.deliveries;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuración de los workers (ADR 0006) y de la política de reintentos (ADR 0003). Cada valor se
 * puede cambiar por variable de entorno, por ejemplo {@code CHASQUI_WORKER_CONCURRENCY}. Los
 * valores por defecto son livianos y no salen de mediciones.
 *
 * @param enabled si la instancia toma entregas; requiere un {@link DeliverySender}
 * @param concurrency entregas simultáneas por instancia
 * @param pollInterval espera entre reclamos cuando no hay trabajo
 * @param shutdownTimeout cuánto se esperan los envíos en curso al apagar
 * @param lease duración del lease de una entrega reclamada
 * @param attemptTimeout tiempo máximo de un intento de envío
 * @param maxAttempts intentos por ciclo antes de pasar a {@code dead}
 * @param retryBase espera antes del segundo intento
 * @param retryMaxDelay tope de la espera nominal entre intentos
 */
@ConfigurationProperties("chasqui.worker")
public record WorkerProperties(
    @DefaultValue("false") boolean enabled,
    @DefaultValue("4") int concurrency,
    @DefaultValue("1s") Duration pollInterval,
    @DefaultValue("20s") Duration shutdownTimeout,
    @DefaultValue("60s") Duration lease,
    @DefaultValue("15s") Duration attemptTimeout,
    @DefaultValue("14") int maxAttempts,
    @DefaultValue("30s") Duration retryBase,
    @DefaultValue("6h") Duration retryMaxDelay) {

  /** Tope de seguridad: cada worker ocupa un hilo y, al guardar, una conexión. */
  static final int MAX_CONCURRENCY = 256;

  /** Valida al arrancar; la aplicación no arranca con una configuración inconsistente. */
  public WorkerProperties {
    require(
        concurrency >= 1 && concurrency <= MAX_CONCURRENCY,
        "concurrency debe estar entre 1 y " + MAX_CONCURRENCY);
    require(positive(pollInterval), "poll-interval debe ser mayor que cero");
    require(
        shutdownTimeout != null && !shutdownTimeout.isNegative(),
        "shutdown-timeout no puede ser negativo");
    require(positive(attemptTimeout), "attempt-timeout debe ser mayor que cero");
    // Invariante 2 del ADR 0006: el lease cubre el intento completo y deja al menos otro tanto
    // de margen para guardar el resultado. Con los valores por defecto: 60 s contra 15 s.
    require(
        positive(lease) && lease.compareTo(attemptTimeout.multipliedBy(2)) > 0,
        "lease debe ser mayor que el doble de attempt-timeout");
    require(maxAttempts >= 1, "max-attempts debe ser al menos 1");
    require(positive(retryBase), "retry-base debe ser mayor que cero");
    require(
        retryMaxDelay != null && retryMaxDelay.compareTo(retryBase) >= 0,
        "retry-max-delay no puede ser menor que retry-base");
  }

  private static boolean positive(Duration duration) {
    return duration != null && duration.isPositive();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException("chasqui.worker: " + message);
    }
  }
}
