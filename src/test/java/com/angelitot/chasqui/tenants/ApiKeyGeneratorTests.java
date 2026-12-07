package com.angelitot.chasqui.tenants;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ApiKeyGeneratorTests {

  @Test
  void generaClavesConElFormatoDelAdr() {
    String key = ApiKeyGenerator.generate();

    assertThat(key).matches("chq_[A-Za-z0-9_-]{43}");
    assertThat(ApiKeyGenerator.looksValid(key)).isTrue();
    assertThat(ApiKeyGenerator.hint(key)).hasSize(8).isEqualTo(key.substring(0, 8));
  }

  @Test
  void noRepiteClaves() {
    Set<String> keys = new HashSet<>();
    for (int i = 0; i < 1000; i++) {
      keys.add(ApiKeyGenerator.generate());
    }

    assertThat(keys).hasSize(1000);
  }

  @Test
  void descartaLoQueNoPuedeSerUnaClave() {
    assertThat(ApiKeyGenerator.looksValid("")).isFalse();
    assertThat(ApiKeyGenerator.looksValid("chq_corta")).isFalse();
    assertThat(ApiKeyGenerator.looksValid("xxx_" + "A".repeat(43))).isFalse();
    assertThat(ApiKeyGenerator.looksValid("chq_" + "A".repeat(42) + " ")).isFalse();
    assertThat(ApiKeyGenerator.looksValid("chq_" + "A".repeat(42) + "'")).isFalse();
  }
}
