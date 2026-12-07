package com.angelitot.chasqui.deliveries;

import static org.assertj.core.api.Assertions.assertThat;

import com.angelitot.chasqui.EmbeddedPostgresSupport;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Benchmark de la cola: cuánto tarda en vaciarse con distintos números de instancias y workers. No
 * corre con {@code mvn verify}; se ejecuta con:
 *
 * <pre>./mvnw -B test -Dtest=QueueBenchmark -Dsurefire.excludedGroups=ninguno</pre>
 *
 * <p>Mide con el reloj de PostgreSQL, desde antes de arrancar los workers hasta el último {@code
 * completed_at}. Escribe los resultados en {@code target/benchmark/resultados.md}.
 */
@Tag("benchmark")
class QueueBenchmark {

  private static final int REPETITIONS = 3;

  private record Scenario(
      String name, int instances, int concurrency, int latencyMs, int deliveries) {}

  private static final List<Scenario> SCENARIOS =
      List.of(
          new Scenario("1 instancia × 4 workers (por defecto)", 1, 4, 0, 10_000),
          new Scenario("1 instancia × 16 workers", 1, 16, 0, 10_000),
          new Scenario("4 instancias × 4 workers", 4, 4, 0, 10_000),
          new Scenario("4 instancias × 16 workers", 4, 16, 0, 10_000),
          new Scenario("1 instancia × 4 workers, receptor de 50 ms", 1, 4, 50, 500),
          new Scenario("1 instancia × 16 workers, receptor de 50 ms", 1, 16, 50, 2_000));

  @Test
  void mideLaCola() throws IOException {
    List<String> report = new ArrayList<>();
    // Primero con durabilidad de producción (fsync y commit síncrono); después con la
    // configuración por defecto del PostgreSQL embebido, para ver cuánto pesa el commit.
    try (EmbeddedPostgres durable =
        EmbeddedPostgres.builder()
            .setServerConfig("fsync", "on")
            .setServerConfig("synchronous_commit", "on")
            .start()) {
      measure(report, "Durabilidad de producción", durable);
    }
    measure(report, "PostgreSQL embebido por defecto", EmbeddedPostgresSupport.start());
    Path out = Path.of("target", "benchmark", "resultados.md");
    Files.createDirectories(out.getParent());
    Files.write(out, report);
    report.forEach(System.out::println);
  }

  private static void measure(List<String> report, String title, EmbeddedPostgres pg) {
    try (QueueTestDatabase db = QueueTestDatabase.create(pg, "benchmark_cola", 80, null)) {
      report.add("## " + title + "\n");
      report.add("| Parámetro | Valor |");
      report.add("|---|---|");
      report.add(
          "| versión | " + db.jdbc.queryForObject("SHOW server_version", String.class) + " |");
      for (String setting :
          List.of("fsync", "synchronous_commit", "shared_buffers", "max_connections")) {
        report.add(
            "| "
                + setting
                + " | "
                + db.jdbc.queryForObject("SHOW " + setting, String.class)
                + " |");
      }
      report.add("\n" + REPETITIONS + " repeticiones por escenario:\n");
      report.add("| Escenario | Entregas | Segundos por repetición | Mediana (entregas/s) |");
      report.add("|---|---|---|---|");
      for (Scenario scenario : SCENARIOS) {
        double[] seconds = new double[REPETITIONS];
        for (int rep = 0; rep < REPETITIONS; rep++) {
          seconds[rep] = run(db, scenario);
        }
        double[] sorted = seconds.clone();
        Arrays.sort(sorted);
        String line =
            String.format(
                Locale.ROOT,
                "| %s | %d | %s | %.0f |",
                scenario.name(),
                scenario.deliveries(),
                Arrays.stream(seconds)
                    .mapToObj(s -> String.format(Locale.ROOT, "%.2f", s))
                    .toList(),
                scenario.deliveries() / sorted[REPETITIONS / 2]);
        System.out.println("BENCH " + title + " " + line);
        report.add(line);
      }
      report.add(
          "\nTablas tras la última repetición: "
              + db.jdbc.queryForMap(
                  "SELECT pg_size_pretty(pg_total_relation_size('deliveries')) AS deliveries,"
                      + " pg_size_pretty(pg_total_relation_size('delivery_attempts')) AS attempts,"
                      + " (SELECT n_dead_tup FROM pg_stat_user_tables WHERE relname = 'deliveries')"
                      + " AS deliveries_dead_tuples")
              + "\n");
    }
  }

  /** Una repetición: carga las entregas, arranca los workers y mide hasta vaciar la cola. */
  private static double run(QueueTestDatabase db, Scenario scenario) {
    db.reset();
    UUID tenant = db.tenant();
    UUID endpoint = db.endpoint(tenant, "enabled");
    db.bulkDeliveries(tenant, endpoint, scenario.deliveries());
    db.jdbc.execute("VACUUM ANALYZE deliveries");
    DeliverySender sender =
        webhook -> {
          if (scenario.latencyMs() > 0) {
            Thread.sleep(scenario.latencyMs());
          }
          return SendResult.succeeded(200);
        };

    Double start =
        db.jdbc.queryForObject("SELECT extract(epoch FROM clock_timestamp())", Double.class);
    for (int i = 0; i < scenario.instances(); i++) {
      db.pool(
              "bench-" + i,
              QueueTestDatabase.props(scenario.concurrency(), Duration.ofSeconds(60), 14),
              sender)
          .start();
    }
    long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
    while (db.jdbc.queryForObject(
            "SELECT count(*) FROM deliveries WHERE status IN ('pending', 'in_flight')",
            Integer.class)
        > 0) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("La cola no se vació en 5 minutos: " + scenario.name());
      }
      sleep(250);
    }
    db.stopPools();
    Double end =
        db.jdbc.queryForObject(
            "SELECT extract(epoch FROM max(completed_at)) FROM deliveries", Double.class);

    // El benchmark también comprueba que no hubo pérdidas ni duplicados.
    assertThat(db.countByStatus("succeeded")).isEqualTo(scenario.deliveries());
    assertThat(db.jdbc.queryForObject("SELECT count(*) FROM delivery_attempts", Integer.class))
        .isEqualTo(scenario.deliveries());
    return end - start;
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
