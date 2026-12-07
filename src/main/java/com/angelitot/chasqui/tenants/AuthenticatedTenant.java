package com.angelitot.chasqui.tenants;

import com.angelitot.chasqui.api.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;

/** El tenant y la clave con que se autenticó la petición actual. */
public record AuthenticatedTenant(UUID tenantId, UUID keyId) {

  static final String ATTRIBUTE = AuthenticatedTenant.class.getName();

  /** Lo deja el interceptor de autenticación; sin él la petición no debió llegar al controlador. */
  public static AuthenticatedTenant of(HttpServletRequest request) {
    if (request.getAttribute(ATTRIBUTE) instanceof AuthenticatedTenant tenant) {
      return tenant;
    }
    throw ApiException.unauthenticated();
  }
}
