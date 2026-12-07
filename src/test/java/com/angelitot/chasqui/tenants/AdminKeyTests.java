package com.angelitot.chasqui.tenants;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AdminKeyTests {

  private static final String VALID = "x".repeat(32);

  @Test
  void sinClaveLaAdministracionQuedaDeshabilitada() {
    AdminKey key = new AdminKey("");

    assertThat(key.enabled()).isFalse();
    assertThat(key.matches("cualquiera")).isFalse();
  }

  @Test
  void unaClaveCortaImpideArrancar() {
    assertThatThrownBy(() -> new AdminKey("x".repeat(31)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("32");
  }

  @Test
  void soloCoincideConLaClaveExacta() {
    AdminKey key = new AdminKey(VALID);

    assertThat(key.enabled()).isTrue();
    assertThat(key.matches(VALID)).isTrue();
    assertThat(key.matches(VALID + "x")).isFalse();
    assertThat(key.matches("y".repeat(32))).isFalse();
    assertThat(key.matches("")).isFalse();
  }
}
