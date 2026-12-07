package com.angelitot.chasqui.deliveries;

/**
 * Resultado de un intento de envío, ya clasificado según el ADR 0003. Los campos opcionales van al
 * historial ({@code delivery_attempts}).
 *
 * @param outcome éxito, fallo reintentable o fallo permanente
 * @param responseStatus código HTTP recibido, si hubo respuesta
 * @param destinationIp IP a la que se conectó, si se llegó a conectar
 * @param responseBodyExcerpt comienzo del cuerpo de la respuesta
 * @param errorKind uno de los valores de {@code ck_delivery_attempts_error_kind}
 * @param errorDetail detalle legible del error
 */
public record SendResult(
    Outcome outcome,
    Integer responseStatus,
    String destinationIp,
    String responseBodyExcerpt,
    String errorKind,
    String errorDetail) {

  /** Clasificación de un intento. */
  public enum Outcome {
    SUCCEEDED,
    RETRYABLE_FAILURE,
    PERMANENT_FAILURE
  }

  public static SendResult succeeded(int status) {
    return new SendResult(Outcome.SUCCEEDED, status, null, null, null, null);
  }

  public static SendResult retryable(Integer status, String errorKind, String detail) {
    return new SendResult(Outcome.RETRYABLE_FAILURE, status, null, null, errorKind, detail);
  }

  public static SendResult permanent(Integer status, String errorKind, String detail) {
    return new SendResult(Outcome.PERMANENT_FAILURE, status, null, null, errorKind, detail);
  }
}
