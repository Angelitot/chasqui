package com.angelitot.chasqui.tenants;

import com.angelitot.chasqui.api.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Protege {@code /v1/admin/**}: 404 si la administración está deshabilitada, 401 si la clave falla.
 */
@Component
class AdminAuthInterceptor implements HandlerInterceptor {

  private final AdminKey adminKey;

  AdminAuthInterceptor(AdminKey adminKey) {
    this.adminKey = adminKey;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (!adminKey.enabled()) {
      throw ApiException.notFound();
    }
    String presented = BearerToken.from(request).orElseThrow(ApiException::unauthenticated);
    if (!adminKey.matches(presented)) {
      throw ApiException.unauthenticated();
    }
    return true;
  }
}
