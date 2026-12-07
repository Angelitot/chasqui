package com.angelitot.chasqui.api;

import java.util.List;
import java.util.Map;

/** Error de negocio que se traduce a un problema HTTP con código estable. */
public class ApiException extends RuntimeException {

  private final ErrorCode code;
  private final List<FieldError> errors;
  private final Map<String, String> headers;

  public ApiException(ErrorCode code, String detail) {
    this(code, detail, List.of(), Map.of());
  }

  public ApiException(
      ErrorCode code, String detail, List<FieldError> errors, Map<String, String> headers) {
    super(detail);
    this.code = code;
    this.errors = errors;
    this.headers = headers;
  }

  public static ApiException invalid(String field, String message) {
    return new ApiException(
        ErrorCode.INVALID_REQUEST,
        "La petición no es válida.",
        List.of(new FieldError(field, message)),
        Map.of());
  }

  public static ApiException invalid(String detail) {
    return new ApiException(ErrorCode.INVALID_REQUEST, detail);
  }

  public static ApiException notFound() {
    return new ApiException(ErrorCode.NOT_FOUND, "El recurso no existe.");
  }

  public static ApiException unauthenticated() {
    // No dice si la clave falta, no existe, está revocada o vencida (ADR 0005).
    return new ApiException(
        ErrorCode.UNAUTHENTICATED,
        "La clave falta o no es válida.",
        List.of(),
        Map.of("WWW-Authenticate", "Bearer"));
  }

  public ErrorCode code() {
    return code;
  }

  public List<FieldError> errors() {
    return errors;
  }

  public Map<String, String> headers() {
    return headers;
  }
}
