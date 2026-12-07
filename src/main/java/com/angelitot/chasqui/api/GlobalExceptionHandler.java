package com.angelitot.chasqui.api;

import com.angelitot.chasqui.observability.CorrelationIdFilter;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Convierte toda excepción en {@code application/problem+json} con el catálogo del ADR 0004. Los
 * errores del framework (ruta inexistente, método, tipo de contenido) pasan por el mismo formato, y
 * los 500 nunca incluyen detalles internos.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  @ExceptionHandler(ApiException.class)
  ResponseEntity<Object> handleApi(ApiException ex) {
    return problem(ex.code(), ex.getMessage(), ex.errors(), ex.headers());
  }

  @ExceptionHandler(DataAccessResourceFailureException.class)
  ResponseEntity<Object> handleDatabaseDown(DataAccessResourceFailureException ex) {
    log.error("Base de datos no disponible", ex);
    return problem(
        ErrorCode.SERVICE_UNAVAILABLE,
        "El servicio no está disponible; reintente en unos segundos.",
        List.of(),
        Map.of("Retry-After", "5"));
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Object> handleUnexpected(Exception ex) {
    log.error("Error no controlado", ex);
    return problem(
        ErrorCode.INTERNAL_ERROR, "Error inesperado. Informe el request_id.", List.of(), Map.of());
  }

  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception ex,
      Object body,
      HttpHeaders headers,
      HttpStatusCode statusCode,
      WebRequest request) {
    int status = statusCode.value();
    ErrorCode code =
        switch (status) {
          case 404 -> ErrorCode.NOT_FOUND;
          case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
          case 413 -> ErrorCode.PAYLOAD_TOO_LARGE;
          case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE;
          default -> status >= 500 ? ErrorCode.INTERNAL_ERROR : ErrorCode.INVALID_REQUEST;
        };
    if (status >= 500) {
      log.error("Error del framework", ex);
    }
    // El detalle es fijo: el mensaje de la excepción del framework puede revelar internos.
    ResponseEntity.BodyBuilder response =
        ResponseEntity.status(code.status()).contentType(MediaType.APPLICATION_PROBLEM_JSON);
    if (headers != null) {
      response.headers(headers);
    }
    return response.body(Problem.of(code, code.title() + ".", requestId(), List.of()));
  }

  private static ResponseEntity<Object> problem(
      ErrorCode code, String detail, List<FieldError> errors, Map<String, String> headers) {
    ResponseEntity.BodyBuilder response =
        ResponseEntity.status(code.status()).contentType(MediaType.APPLICATION_PROBLEM_JSON);
    headers.forEach(response::header);
    return response.body(Problem.of(code, detail, requestId(), errors));
  }

  private static String requestId() {
    return MDC.get(CorrelationIdFilter.MDC_KEY);
  }
}
