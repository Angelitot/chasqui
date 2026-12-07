package com.angelitot.chasqui;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * PostgreSQL real (binarios de la misma versión mayor que producción, ver ADR 0001) arrancado en
 * proceso, sin Docker. Una sola instancia por JVM de pruebas; se cierra al terminar la JVM.
 */
public final class EmbeddedPostgresSupport {

  private static EmbeddedPostgres instance;

  private EmbeddedPostgresSupport() {}

  /** Arranca (una vez) un PostgreSQL con directorio de datos temporal. */
  public static synchronized EmbeddedPostgres start() {
    if (instance == null) {
      try {
        instance = EmbeddedPostgres.builder().start();
        Runtime.getRuntime().addShutdownHook(new Thread(EmbeddedPostgresSupport::stop));
      } catch (IOException e) {
        throw new UncheckedIOException("No se pudo arrancar PostgreSQL embebido", e);
      }
    }
    return instance;
  }

  /** Arranca un PostgreSQL que conserva sus datos en {@code dataDir} entre ejecuciones. */
  public static EmbeddedPostgres startPersistent(Path dataDir, int port) throws IOException {
    return EmbeddedPostgres.builder()
        .setPort(port)
        .setDataDirectory(dataDir)
        .setCleanDataDirectory(false)
        .start();
  }

  /** Publica la conexión del PostgreSQL embebido como propiedades de Spring. */
  public static void register(DynamicPropertyRegistry registry) {
    EmbeddedPostgres pg = start();
    registry.add("spring.datasource.url", () -> jdbcUrl(pg));
    registry.add("spring.datasource.username", () -> "postgres");
    registry.add("spring.datasource.password", () -> "postgres");
  }

  public static String jdbcUrl(EmbeddedPostgres pg) {
    return pg.getJdbcUrl("postgres", "postgres");
  }

  private static synchronized void stop() {
    if (instance != null) {
      try {
        instance.close();
      } catch (IOException ignored) {
        // Cierre al salir de la JVM: nada útil que hacer.
      }
      instance = null;
    }
  }
}
