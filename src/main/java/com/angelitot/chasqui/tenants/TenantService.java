package com.angelitot.chasqui.tenants;

import com.angelitot.chasqui.api.ApiException;
import com.angelitot.chasqui.api.ErrorCode;
import com.angelitot.chasqui.api.Ids;
import com.angelitot.chasqui.api.Sha256;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Alta de tenants y emisión de API keys. La clave en claro solo existe en la respuesta. */
@Service
class TenantService {

  /** Máximo de claves activas por tenant (ADR 0005). */
  static final int MAX_ACTIVE_KEYS = 5;

  private static final Logger log = LoggerFactory.getLogger(TenantService.class);

  record TenantView(UUID id, String name, String status, Instant createdAt) {}

  record IssuedKey(UUID id, String name, String key, String keyHint, Instant createdAt) {}

  record CreatedTenant(TenantView tenant, IssuedKey apiKey) {}

  private final TenantRepository repository;

  TenantService(TenantRepository repository) {
    this.repository = repository;
  }

  /** Crea el tenant y su primera clave, {@code inicial} y sin vencimiento, en una transacción. */
  @Transactional
  CreatedTenant createTenant(String name) {
    UUID tenantId = Ids.newId();
    Instant createdAt = repository.insertTenant(tenantId, name);
    IssuedKey key = insertKey(tenantId, "inicial");
    log.info("Tenant creado: tenantId={}", tenantId);
    return new CreatedTenant(new TenantView(tenantId, name, "active", createdAt), key);
  }

  /** Emite otra clave para un tenant existente; respeta el máximo de claves activas. */
  @Transactional
  IssuedKey issueKey(UUID tenantId, String name) {
    // El bloqueo de fila evita que dos emisiones simultáneas superen el máximo.
    repository.lockTenantStatus(tenantId).orElseThrow(ApiException::notFound);
    if (repository.countActiveKeys(tenantId) >= MAX_ACTIVE_KEYS) {
      throw new ApiException(
          ErrorCode.LIMIT_REACHED,
          "El tenant ya tiene " + MAX_ACTIVE_KEYS + " claves activas; revoque alguna.");
    }
    IssuedKey key = insertKey(tenantId, name);
    log.info("API key emitida: tenantId={} keyId={}", tenantId, key.id());
    return key;
  }

  private IssuedKey insertKey(UUID tenantId, String name) {
    String plain = ApiKeyGenerator.generate();
    UUID keyId = Ids.newId();
    byte[] hash = Sha256.of(plain.getBytes(StandardCharsets.US_ASCII));
    String hint = ApiKeyGenerator.hint(plain);
    Instant createdAt = repository.insertApiKey(tenantId, keyId, name, hash, hint, null);
    return new IssuedKey(keyId, name, plain, hint, createdAt);
  }
}
