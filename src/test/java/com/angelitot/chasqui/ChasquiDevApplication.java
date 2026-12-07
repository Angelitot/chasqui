package com.angelitot.chasqui;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;

/**
 * Arranque para desarrollo local sin Docker: levanta un PostgreSQL embebido con los datos
 * persistidos en {@code .dev-data/postgres} (ignorada por git) y arranca la aplicación contra él
 * con el perfil {@code dev}. Los datos sobreviven entre ejecuciones; para empezar de cero se borra
 * la carpeta.
 *
 * <p>Comando: {@code ./mvnw spring-boot:test-run
 * -Dspring-boot.run.main-class=com.angelitot.chasqui.ChasquiDevApplication}
 */
public final class ChasquiDevApplication {

  /** Puerto fijo para poder conectar un cliente SQL (usuario y clave: postgres). */
  private static final int PG_PORT = 54329;

  private ChasquiDevApplication() {}

  public static void main(String[] args) throws Exception {
    Path dataDir = Path.of(".dev-data", "postgres").toAbsolutePath();
    Files.createDirectories(dataDir);

    EmbeddedPostgres pg = EmbeddedPostgresSupport.startPersistent(dataDir, PG_PORT);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  try {
                    pg.close();
                  } catch (Exception ignored) {
                    // Cierre al salir de la JVM: nada útil que hacer.
                  }
                }));

    SpringApplication app = new SpringApplication(ChasquiApplication.class);
    app.setAdditionalProfiles("dev");
    // Como argumentos de línea de comandos: tienen prioridad sobre cualquier variable de entorno.
    app.run(
        "--spring.datasource.url=" + EmbeddedPostgresSupport.jdbcUrl(pg),
        "--spring.datasource.username=postgres",
        "--spring.datasource.password=postgres");
  }
}
