package com.angelitot.chasqui.tenants;

import com.angelitot.chasqui.api.Sha256;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Clave de administración (variable {@code CHASQUI_ADMIN_KEY}, ADR 0005). Sin definir, la
 * administración queda deshabilitada; definida con menos de 32 caracteres, la aplicación no
 * arranca. Solo guarda el SHA-256 y compara en tiempo constante.
 */
@Component
class AdminKey {

  static final int MIN_LENGTH = 32;

  private final byte[] digest;

  AdminKey(@Value("${chasqui.admin-key:}") String key) {
    if (key.isEmpty()) {
      this.digest = null;
    } else if (key.length() < MIN_LENGTH) {
      throw new IllegalStateException(
          "CHASQUI_ADMIN_KEY debe tener al menos " + MIN_LENGTH + " caracteres");
    } else {
      this.digest = Sha256.of(key.getBytes(StandardCharsets.UTF_8));
    }
  }

  boolean enabled() {
    return digest != null;
  }

  boolean matches(String presented) {
    if (digest == null) {
      return false;
    }
    // Se comparan los hashes, que tienen siempre el mismo largo, con MessageDigest.isEqual.
    return MessageDigest.isEqual(digest, Sha256.of(presented.getBytes(StandardCharsets.UTF_8)));
  }
}
