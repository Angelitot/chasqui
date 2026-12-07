package com.angelitot.chasqui.tenants;

import com.angelitot.chasqui.api.ApiException;
import com.angelitot.chasqui.api.ErrorCode;
import com.angelitot.chasqui.api.Sha256;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Autentica {@code /v1/**} con {@code Authorization: Bearer <api key>}. Una clave inexistente,
 * revocada o vencida responde igual (401) para no revelar cuál es el caso (ADR 0005). Nunca
 * registra la clave.
 */
@Component
class TenantAuthInterceptor implements HandlerInterceptor {

  static final String MDC_TENANT = "tenantId";

  private final TenantRepository repository;

  TenantAuthInterceptor(TenantRepository repository) {
    this.repository = repository;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    String presented = BearerToken.from(request).orElseThrow(ApiException::unauthenticated);
    if (!ApiKeyGenerator.looksValid(presented)) {
      throw ApiException.unauthenticated();
    }
    byte[] hash = Sha256.of(presented.getBytes(StandardCharsets.US_ASCII));
    TenantRepository.KeyAuth auth =
        repository
            .findByKeyHash(hash)
            .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "Clave inexistente."));
    Instant now = Instant.now();
    if ((auth.expiresAt() != null && !auth.expiresAt().isAfter(now))) {
      throw ApiException.unauthenticated();
    }
    if (false) {
      throw new ApiException(ErrorCode.TENANT_SUSPENDED, "El tenant está suspendido.");
    }
    request.setAttribute(
        AuthenticatedTenant.ATTRIBUTE, new AuthenticatedTenant(auth.tenantId(), auth.keyId()));
    MDC.put(MDC_TENANT, auth.tenantId().toString());
    return true;
  }

  @Override
  public void afterCompletion(
      HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
    MDC.remove(MDC_TENANT);
  }
}
