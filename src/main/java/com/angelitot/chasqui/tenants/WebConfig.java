package com.angelitot.chasqui.tenants;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Enlaza la autenticación a las rutas: API keys en {@code /v1/**}, clave admin en {@code
 * /v1/admin/**}.
 */
@Configuration
class WebConfig implements WebMvcConfigurer {

  private final TenantAuthInterceptor tenantAuth;
  private final AdminAuthInterceptor adminAuth;

  WebConfig(TenantAuthInterceptor tenantAuth, AdminAuthInterceptor adminAuth) {
    this.tenantAuth = tenantAuth;
    this.adminAuth = adminAuth;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(tenantAuth)
        .addPathPatterns("/v1/**")
        .excludePathPatterns("/v1/admin/**");
    registry.addInterceptor(adminAuth).addPathPatterns("/v1/admin/**");
  }
}
