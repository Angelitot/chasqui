package com.angelitot.chasqui.api;

import com.fasterxml.uuid.Generators;
import com.fasterxml.uuid.impl.TimeBasedEpochRandomGenerator;
import java.util.UUID;

/** Genera UUIDv7 en la aplicación: ordenados por tiempo y con bits aleatorios (ADR 0002). */
public final class Ids {

  private static final TimeBasedEpochRandomGenerator GENERATOR =
      Generators.timeBasedEpochRandomGenerator();

  private Ids() {}

  public static UUID newId() {
    return GENERATOR.generate();
  }

  /** Un id de ruta que no es un UUID no puede existir: responde como un recurso inexistente. */
  public static UUID parseOrNotFound(String text) {
    try {
      return UUID.fromString(text);
    } catch (IllegalArgumentException e) {
      throw ApiException.notFound();
    }
  }
}
