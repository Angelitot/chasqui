package com.angelitot.chasqui.deliveries;

import static com.angelitot.chasqui.deliveries.QueueTestDatabase.await;
import static com.angelitot.chasqui.deliveries.QueueTestDatabase.props;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Reclamo concurrente de la cola (ADR 0006) contra PostgreSQL real. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ColaDeEntregasTests {

  private static final Duration LEASE = Duration.ofSeconds(30);

  private QueueTestDatabase db;
  private UUID tenant;
  private UUID endpoint;

  @BeforeAll
  void crearBase() {
    db = QueueTestDatabase.create("cola_tests", 12);
  }

  @AfterAll
  void cerrarBase() {
    db.close();
  }

  @BeforeEach
  void limpiar() {
    db.reset();
    tenant = db.tenant();
    endpoint = db.endpoint(tenant, "enabled");
  }

  @AfterEach
  void detener() {
    db.stopPools();
  }

  @Test
  void cuatroWorkersEntreganMilEntregasSinPerderNiDuplicarNinguna() {
    db.bulkDeliveries(tenant, endpoint, 1000);
    Map<UUID, AtomicInteger> sends = new ConcurrentHashMap<>();
    DeliverySender sender =
        webhook -> {
          sends.computeIfAbsent(webhook.deliveryId(), id -> new AtomicInteger()).incrementAndGet();
          Thread.sleep(ThreadLocalRandom.current().nextInt(2));
          return SendResult.succeeded(200);
        };
    // Cuatro instancias de un worker cada una: cuatro reclamos compitiendo por las mismas filas.
    for (int i = 1; i <= 4; i++) {
      db.pool("w" + i, props(1, LEASE, 14), sender).start();
    }

    await(Duration.ofSeconds(120), () -> db.countByStatus("succeeded") == 1000, "1000 entregadas");

    assertThat(sends).hasSize(1000);
    assertThat(sends.values()).allSatisfy(count -> assertThat(count.get()).isEqualTo(1));
    assertThat(db.jdbc.queryForObject("SELECT max(attempt_count) FROM deliveries", Integer.class))
        .isEqualTo(1);
    assertThat(
            db.jdbc.queryForList(
                "SELECT outcome, count(*) AS n FROM delivery_attempts GROUP BY outcome"))
        .containsExactly(Map.of("outcome", "succeeded", "n", 1000L));
  }

  @Test
  void unReclamoNoEsperaLasFilasQueOtroReclamoTieneBloqueadas() throws Exception {
    for (int i = 0; i < 4; i++) {
      db.delivery(tenant, endpoint, 0);
    }
    TransactionTemplate tx =
        new TransactionTemplate(new DataSourceTransactionManager(db.dataSource));
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService threads = Executors.newFixedThreadPool(2);
    try {
      // Un reclamo de 2 que queda dentro de su transacción, con las filas bloqueadas.
      Future<List<ClaimedDelivery>> holder =
          threads.submit(
              () ->
                  tx.execute(
                      status -> {
                        List<ClaimedDelivery> claimed = db.queue.claim(2, LEASE, 14);
                        locked.countDown();
                        awaitQuietly(release);
                        return claimed;
                      }));
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

      Future<List<ClaimedDelivery>> other = threads.submit(() -> db.queue.claim(4, LEASE, 14));
      List<ClaimedDelivery> otherClaimed = other.get(5, TimeUnit.SECONDS);
      release.countDown();

      assertThat(otherClaimed).hasSize(2);
      Set<UUID> held = ids(holder.get(10, TimeUnit.SECONDS));
      assertThat(held).hasSize(2).doesNotContainAnyElementsOf(ids(otherClaimed));
    } finally {
      release.countDown();
      threads.shutdownNow();
    }
  }

  @Test
  void nuncaReclamaMasEntregasQueWorkersLibres() {
    for (int i = 0; i < 5; i++) {
      db.delivery(tenant, endpoint, 0);
    }
    CountDownLatch release = new CountDownLatch(1);
    db.pool(
            "limitado",
            props(2, LEASE, 14),
            webhook -> {
              release.await();
              return SendResult.succeeded(200);
            })
        .start();

    await(Duration.ofSeconds(10), () -> db.countByStatus("in_flight") == 2, "2 en curso");
    sleep(Duration.ofMillis(600));

    assertThat(db.countByStatus("in_flight")).isEqualTo(2);
    assertThat(db.countByStatus("pending")).isEqualTo(3);
    release.countDown();
    await(Duration.ofSeconds(10), () -> db.countByStatus("succeeded") == 5, "5 entregadas");
  }

  @Test
  void noTomaUnaEntregaAntesDeSuFechaProgramada() {
    UUID soon = db.delivery(tenant, endpoint, 2.0);
    UUID later = db.delivery(tenant, endpoint, 3600);
    List<UUID> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
    db.pool(
            "programada",
            props(2, LEASE, 14),
            webhook -> {
              sent.add(webhook.deliveryId());
              return SendResult.succeeded(200);
            })
        .start();

    sleep(Duration.ofMillis(1000));
    assertThat(sent).isEmpty();
    assertThat(db.status(soon)).isEqualTo("pending");

    await(Duration.ofSeconds(10), () -> "succeeded".equals(db.status(soon)), "la próxima");
    sleep(Duration.ofMillis(300));
    assertThat(sent).containsExactly(soon);
    assertThat(db.status(later)).isEqualTo("pending");
  }

  private static Set<UUID> ids(List<ClaimedDelivery> claimed) {
    return claimed.stream().map(ClaimedDelivery::id).collect(Collectors.toSet());
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void sleep(Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
