package com.angelitot.chasqui.deliveries;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RetryPolicyTests {

  private static RetryPolicy withRandom(double random) {
    return new RetryPolicy(Duration.ofSeconds(30), Duration.ofHours(6), () -> random);
  }

  @Test
  void sinJitterSigueLaTablaDelAdr0003() {
    RetryPolicy nominal = withRandom(0.5); // factor 1,0

    assertThat(nominal.delayAfter(1)).isEqualTo(Duration.ofSeconds(30));
    assertThat(nominal.delayAfter(2)).isEqualTo(Duration.ofMinutes(1));
    assertThat(nominal.delayAfter(5)).isEqualTo(Duration.ofMinutes(8));
    assertThat(nominal.delayAfter(10)).isEqualTo(Duration.ofMinutes(256));
    assertThat(nominal.delayAfter(11)).isEqualTo(Duration.ofHours(6));
    assertThat(nominal.delayAfter(13)).isEqualTo(Duration.ofHours(6));
  }

  @Test
  void elJitterQuedaEntreMenos20YMas20PorCiento() {
    assertThat(withRandom(0.0).delayAfter(1)).isEqualTo(Duration.ofSeconds(24));
    assertThat(withRandom(0.999_999).delayAfter(1))
        .isGreaterThan(Duration.ofSeconds(35))
        .isLessThanOrEqualTo(Duration.ofSeconds(36));
  }

  @Test
  void conExponentesEnormesMandaElTopeSinDesbordar() {
    assertThat(withRandom(0.5).delayAfter(64)).isEqualTo(Duration.ofHours(6));
    assertThat(withRandom(0.5).delayAfter(1_000)).isEqualTo(Duration.ofHours(6));
  }
}
