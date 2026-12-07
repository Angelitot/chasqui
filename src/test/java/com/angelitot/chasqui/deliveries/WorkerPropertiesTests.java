package com.angelitot.chasqui.deliveries;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class WorkerPropertiesTests {

  private static WorkerProperties with(
      int concurrency, Duration lease, Duration attemptTimeout, int maxAttempts) {
    return new WorkerProperties(
        true,
        concurrency,
        Duration.ofSeconds(1),
        Duration.ofSeconds(20),
        lease,
        attemptTimeout,
        maxAttempts,
        Duration.ofSeconds(30),
        Duration.ofHours(6));
  }

  @Test
  void losValoresDelAdr0006SonValidos() {
    assertThatCode(() -> with(4, Duration.ofSeconds(60), Duration.ofSeconds(15), 14))
        .doesNotThrowAnyException();
  }

  @Test
  void elLeaseDebeSuperarElDobleDelTiempoDelIntento() {
    assertThatThrownBy(() -> with(4, Duration.ofSeconds(30), Duration.ofSeconds(15), 14))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("lease");
    assertThatCode(() -> with(4, Duration.ofSeconds(31), Duration.ofSeconds(15), 14))
        .doesNotThrowAnyException();
  }

  @Test
  void rechazaConcurrenciaOPresupuestoFueraDeRango() {
    assertThatThrownBy(() -> with(0, Duration.ofSeconds(60), Duration.ofSeconds(15), 14))
        .hasMessageContaining("concurrency");
    assertThatThrownBy(() -> with(257, Duration.ofSeconds(60), Duration.ofSeconds(15), 14))
        .hasMessageContaining("concurrency");
    assertThatThrownBy(() -> with(4, Duration.ofSeconds(60), Duration.ofSeconds(15), 0))
        .hasMessageContaining("max-attempts");
  }
}
