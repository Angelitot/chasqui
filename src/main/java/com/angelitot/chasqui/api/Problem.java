package com.angelitot.chasqui.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Cuerpo de error {@code application/problem+json} (RFC 9457, ADR 0004). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Problem(
    String type,
    String title,
    int status,
    String detail,
    String code,
    @JsonProperty("request_id") String requestId,
    List<FieldError> errors) {

  /** Los {@code type} apuntan al encabezado del catálogo de errores del ADR 0004. */
  static final String TYPE_BASE =
      "https://github.com/Angelitot/chasqui/blob/main/docs/adr/0004-contrato-api.md#";

  public static Problem of(
      ErrorCode code, String detail, String requestId, List<FieldError> errors) {
    return new Problem(
        TYPE_BASE + code.code(),
        code.title(),
        code.status().value(),
        detail,
        code.code(),
        requestId,
        errors == null || errors.isEmpty() ? null : errors);
  }
}
