package com.angelitot.chasqui.api;

import org.springframework.http.HttpStatus;

/** Catálogo de errores del ADR 0004. El {@code code} es parte del contrato público. */
public enum ErrorCode {
  INVALID_REQUEST("invalid-request", HttpStatus.BAD_REQUEST, "Petición inválida"),
  LIMIT_REACHED("limit-reached", HttpStatus.CONFLICT, "Límite del tenant alcanzado"),
  IDEMPOTENCY_KEY_MISSING(
      "idempotency-key-missing", HttpStatus.BAD_REQUEST, "Falta el header Idempotency-Key"),
  IDEMPOTENCY_KEY_INVALID(
      "idempotency-key-invalid", HttpStatus.BAD_REQUEST, "Idempotency-Key inválida"),
  IDEMPOTENCY_KEY_REUSED(
      "idempotency-key-reused",
      HttpStatus.valueOf(422),
      "Idempotency-Key reutilizada con otro cuerpo"),
  IDEMPOTENCY_KEY_IN_USE(
      "idempotency-key-in-use", HttpStatus.CONFLICT, "Hay otra petición en curso con esa clave"),
  UNAUTHENTICATED("unauthenticated", HttpStatus.UNAUTHORIZED, "No autenticado"),
  TENANT_SUSPENDED("tenant-suspended", HttpStatus.FORBIDDEN, "Tenant suspendido"),
  NOT_FOUND("not-found", HttpStatus.NOT_FOUND, "No encontrado"),
  METHOD_NOT_ALLOWED("method-not-allowed", HttpStatus.METHOD_NOT_ALLOWED, "Método no permitido"),
  PAYLOAD_TOO_LARGE("payload-too-large", HttpStatus.valueOf(413), "Cuerpo demasiado grande"),
  UNSUPPORTED_MEDIA_TYPE(
      "unsupported-media-type", HttpStatus.UNSUPPORTED_MEDIA_TYPE, "El cuerpo no es JSON"),
  INTERNAL_ERROR("internal-error", HttpStatus.INTERNAL_SERVER_ERROR, "Error interno"),
  SERVICE_UNAVAILABLE(
      "service-unavailable", HttpStatus.SERVICE_UNAVAILABLE, "Servicio no disponible");

  private final String code;
  private final HttpStatus status;
  private final String title;

  ErrorCode(String code, HttpStatus status, String title) {
    this.code = code;
    this.status = status;
    this.title = title;
  }

  public String code() {
    return code;
  }

  public HttpStatus status() {
    return status;
  }

  public String title() {
    return title;
  }
}
