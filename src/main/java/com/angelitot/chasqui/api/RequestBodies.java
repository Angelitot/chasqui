package com.angelitot.chasqui.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lectura estricta de cuerpos JSON: exige {@code application/json}, limita el tamaño (ADR 0003) y
 * rechaza campos desconocidos (ADR 0004). Trabaja con los bytes originales porque la huella de
 * idempotencia se calcula sobre ellos.
 */
public final class RequestBodies {

  /** Límite del cuerpo de cualquier petición: 256 KiB (ADR 0003). */
  public static final int MAX_BYTES = 10 * 1024 * 1024;

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private RequestBodies() {}

  /** Falla con 415 si el cuerpo no es {@code application/json}. */
  public static void requireJson(HttpServletRequest request) {
    String contentType = request.getContentType();
    if (contentType == null) {
      throw unsupported();
    }
    String mime = contentType.split(";", 2)[0].trim();
    if (!mime.equalsIgnoreCase("application/json")) {
      throw unsupported();
    }
  }

  /** Lee el cuerpo completo; falla con 413 si supera {@link #MAX_BYTES}. */
  public static byte[] read(HttpServletRequest request) throws IOException {
    if (request.getContentLengthLong() > MAX_BYTES) {
      throw tooLarge();
    }
    try (InputStream in = request.getInputStream()) {
      byte[] body = in.readNBytes(MAX_BYTES + 1);
      if (body.length > MAX_BYTES) {
        throw tooLarge();
      }
      return body;
    }
  }

  /** Interpreta los bytes como un objeto JSON; 400 si no lo es. */
  public static JsonNode parseObject(byte[] body) {
    JsonNode node;
    try {
      node = MAPPER.readTree(body);
    } catch (JacksonException e) {
      throw ApiException.invalid("El cuerpo no es un JSON válido.");
    }
    if (node == null || !node.isObject()) {
      throw ApiException.invalid("El cuerpo debe ser un objeto JSON.");
    }
    return node;
  }

  /** Agrega un error por cada campo del objeto que no esté en {@code allowed}. */
  public static void rejectUnknownFields(
      JsonNode object, Set<String> allowed, List<FieldError> errors) {
    for (Map.Entry<String, JsonNode> entry : object.properties()) {
      if (!allowed.contains(entry.getKey())) {
        errors.add(new FieldError(entry.getKey(), "Campo desconocido."));
      }
    }
  }

  /** Texto de un campo obligatorio; agrega el error y devuelve {@code null} si no es válido. */
  public static String requiredText(
      JsonNode object, String field, int maxLength, List<FieldError> errors) {
    JsonNode value = object.get(field);
    if (value == null || value.isNull()) {
      errors.add(new FieldError(field, "Es obligatorio."));
      return null;
    }
    if (!value.isTextual()) {
      errors.add(new FieldError(field, "Debe ser un texto."));
      return null;
    }
    String text = value.asText();
    if (text.isBlank() || text.length() > maxLength) {
      errors.add(new FieldError(field, "Debe tener entre 1 y " + maxLength + " caracteres."));
      return null;
    }
    return text;
  }

  /** Lanza 400 con los errores acumulados, si hay alguno. */
  public static void failIfAny(List<FieldError> errors) {
    if (!errors.isEmpty()) {
      throw new ApiException(
          ErrorCode.INVALID_REQUEST,
          "La petición no es válida.",
          new ArrayList<>(errors),
          Map.of());
    }
  }

  private static ApiException unsupported() {
    return new ApiException(
        ErrorCode.UNSUPPORTED_MEDIA_TYPE, "El cuerpo debe ser application/json.");
  }

  private static ApiException tooLarge() {
    return new ApiException(
        ErrorCode.PAYLOAD_TOO_LARGE, "El cuerpo supera el máximo de " + MAX_BYTES + " bytes.");
  }
}
