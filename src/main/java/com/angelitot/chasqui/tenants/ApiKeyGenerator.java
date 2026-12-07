package com.angelitot.chasqui.tenants;

import java.security.SecureRandom;
import java.util.Base64;

/** Genera claves {@code chq_} + 43 caracteres base64url (32 bytes aleatorios, ADR 0005). */
final class ApiKeyGenerator {

  static final String PREFIX = "chq_";
  static final int KEY_LENGTH = PREFIX.length() + 43;
  private static final int HINT_LENGTH = 8;
  private static final SecureRandom RANDOM = new SecureRandom();

  private ApiKeyGenerator() {}

  static String generate() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** Primeros caracteres, para reconocer la clave en listados sin guardarla. */
  static String hint(String key) {
    return key.substring(0, HINT_LENGTH);
  }

  /** Descarta antes de tocar la base lo que no puede ser una clave nuestra. */
  static boolean looksValid(String key) {
    return key.length() == KEY_LENGTH
        && key.startsWith(PREFIX)
        && key.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '-' || c == '_');
  }
}
