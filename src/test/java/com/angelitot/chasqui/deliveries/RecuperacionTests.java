package com.angelitot.chasqui.deliveries;

import static com.angelitot.chasqui.deliveries.QueueTestDatabase.await;
import static com.angelitot.chasqui.deliveries.QueueTestDatabase.props;
import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** Lease, fencing, barrido, reintentos y apagado (ADR 0006, Escenarios de fallo). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecuperacionTests {

  /** Corto para que la prueba no espere minutos; el validador exige más del doble del intento. */
  private static final Duration LEASE = Duration.ofSeconds(3);

  private QueueTestDatabase db;
  private UUID tenant;
  private UUID endpoint;

  @BeforeAll
  void crearBase() {
    db = QueueTestDatabase.create("recuperacion_tests", 10);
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
  void siUnWorkerMuereAMitadDeUnaEntregaOtroLaReclamaAlVencerElLease() throws Exception {
    UUID delivery = db.delivery(tenant, endpoint, 0);
    CountDownLatch started = new CountDownLatch(1);
    WorkerPool dying = db.pool("a", props(1, LEASE, 14), blockingSender(started, null));
    dying.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    dying.kill();

    AtomicInteger sends = new AtomicInteger();
    db.pool(
            "b",
            props(1, LEASE, 14),
            webhook -> {
              sends.incrementAndGet();
              return SendResult.succeeded(200);
            })
        .start();

    // Mientras el lease del muerto sigue vigente, nadie más la toma.
    Thread.sleep(800);
    assertThat(sends).hasValue(0);
    assertThat(db.status(delivery)).isEqualTo("in_flight");

    await(Duration.ofSeconds(10), () -> "succeeded".equals(db.status(delivery)), "recuperada");
    assertThat(sends).hasValue(1);
    assertThat(db.attemptCount(delivery)).isEqualTo(2);
    assertThat(db.outcomes(delivery)).containsExactly("lease_expired", "succeeded");
  }

  @Test
  void elFalloDeUnWorkerLentoNoSeAplicaSiElLeaseYaEsDeOtro() throws Exception {
    UUID delivery = db.delivery(tenant, endpoint, 0);
    CountDownLatch slowStarted = new CountDownLatch(1);
    CountDownLatch releaseSlow = new CountDownLatch(1);
    SimpleMeterRegistry slowMetrics = new SimpleMeterRegistry();
    db.pool(
            "lento",
            props(1, LEASE, 14),
            webhook -> {
              slowStarted.countDown();
              releaseSlow.await();
              return SendResult.retryable(503, "http_status", "Service Unavailable");
            },
            slowMetrics)
        .start();
    assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
    CountDownLatch fastStarted = new CountDownLatch(1);
    CountDownLatch releaseFast = new CountDownLatch(1);
    db.pool("rapido", props(1, LEASE, 14), blockingSender(fastStarted, releaseFast)).start();
    assertThat(fastStarted.await(10, TimeUnit.SECONDS)).isTrue();

    releaseSlow.countDown();
    await(
        Duration.ofSeconds(5),
        () -> db.outcomes(delivery).get(0).equals("retryable_failure"),
        "el lento registra su intento");

    // Su fallo queda en el historial, pero la entrega sigue siendo del segundo worker.
    assertThat(db.status(delivery)).isEqualTo("in_flight");
    assertThat(db.attemptCount(delivery)).isEqualTo(2);
    assertThat(slowMetrics.get("chasqui.deliveries.fencing.discarded").counter().count())
        .isEqualTo(1.0);
    releaseFast.countDown();
    await(Duration.ofSeconds(5), () -> "succeeded".equals(db.status(delivery)), "entregada");
    assertThat(db.outcomes(delivery)).containsExactly("retryable_failure", "succeeded");
  }

  @Test
  void unExitoTardioGanaAunqueOtroWorkerLaHayaDeclaradoDead() throws Exception {
    UUID delivery = db.delivery(tenant, endpoint, 0);
    CountDownLatch slowStarted = new CountDownLatch(1);
    CountDownLatch releaseSlow = new CountDownLatch(1);
    db.pool("lento", props(1, LEASE, 14), blockingSender(slowStarted, releaseSlow)).start();
    assertThat(slowStarted.await(5, TimeUnit.SECONDS)).isTrue();
    db.pool(
            "rechazo",
            props(1, LEASE, 14),
            webhook -> SendResult.permanent(410, "http_status", "Gone"))
        .start();
    await(Duration.ofSeconds(10), () -> "dead".equals(db.status(delivery)), "dead por el 410");
    assertThat(db.deadReason(delivery)).isEqualTo("permanent_failure");

    releaseSlow.countDown();

    await(Duration.ofSeconds(5), () -> "succeeded".equals(db.status(delivery)), "gana el éxito");
    assertThat(db.deadReason(delivery)).isNull();
    assertThat(db.outcomes(delivery)).containsExactly("succeeded", "permanent_failure");
  }

  @Test
  void elBarridoPasaADeadLoQueVencioSinPresupuestoYReclamaElResto() {
    UUID exhausted = abandonedAfter(3);
    UUID withBudget = abandonedAfter(2);
    List<UUID> sent = new CopyOnWriteArrayList<>();
    db.pool(
            "barrido",
            props(1, LEASE, 3),
            webhook -> {
              sent.add(webhook.deliveryId());
              return SendResult.succeeded(200);
            })
        .start();

    await(Duration.ofSeconds(5), () -> "dead".equals(db.status(exhausted)), "barrida");
    await(Duration.ofSeconds(5), () -> "succeeded".equals(db.status(withBudget)), "reclamada");
    assertThat(db.deadReason(exhausted)).isEqualTo("attempts_exhausted");
    assertThat(db.outcomes(exhausted))
        .containsExactly("retryable_failure", "retryable_failure", "lease_expired");
    assertThat(db.outcomes(withBudget))
        .containsExactly("retryable_failure", "lease_expired", "succeeded");
    assertThat(sent).containsExactly(withBudget);
  }

  @Test
  void reintentaConEsperaYAlAgotarElPresupuestoPasaADead() {
    UUID delivery = db.delivery(tenant, endpoint, 0);
    AtomicInteger sends = new AtomicInteger();
    db.pool(
            "reintentos",
            props(1, LEASE, 3),
            webhook -> {
              sends.incrementAndGet();
              return SendResult.retryable(503, "http_status", "Service Unavailable");
            })
        .start();

    await(Duration.ofSeconds(10), () -> "dead".equals(db.status(delivery)), "agotada");
    assertThat(db.deadReason(delivery)).isEqualTo("attempts_exhausted");
    assertThat(sends).hasValue(3);
    assertThat(db.outcomes(delivery)).containsOnly("retryable_failure").hasSize(3);
    // Cada intento empieza después de la espera (base 100 ms, jitter de -20 % como mínimo).
    List<Map<String, Object>> times =
        db.jdbc.queryForList(
            "SELECT started_at, finished_at FROM delivery_attempts WHERE delivery_id = ?"
                + " ORDER BY attempt_number",
            delivery);
    for (int i = 1; i < times.size(); i++) {
      long gap =
          ((Timestamp) times.get(i).get("started_at")).getTime()
              - ((Timestamp) times.get(i - 1).get("finished_at")).getTime();
      assertThat(gap).as("espera antes del intento %d", i + 1).isGreaterThanOrEqualTo(80);
    }
  }

  @Test
  void clasificaSegunElEstadoDelEndpointYElResultado() {
    UUID disabled = db.delivery(tenant, db.endpoint(tenant, "disabled"), 0);
    UUID deleted = db.delivery(tenant, db.endpoint(tenant, "deleted"), 0);
    UUID rejected = db.delivery(tenant, endpoint, 0);
    List<UUID> sent = new CopyOnWriteArrayList<>();
    db.pool(
            "clasifica",
            props(2, LEASE, 14),
            webhook -> {
              sent.add(webhook.deliveryId());
              return SendResult.permanent(404, "http_status", "Not Found");
            })
        .start();

    await(
        Duration.ofSeconds(10),
        () -> db.countByStatus("pending") + db.countByStatus("in_flight") == 0,
        "las tres terminan");
    assertThat(db.status(disabled)).isEqualTo("dead");
    assertThat(db.deadReason(disabled)).isEqualTo("endpoint_disabled");
    assertThat(db.outcomes(disabled)).containsExactly("not_sent");
    assertThat(db.status(deleted)).isEqualTo("canceled");
    assertThat(db.outcomes(deleted)).containsExactly("not_sent");
    assertThat(db.status(rejected)).isEqualTo("dead");
    assertThat(db.deadReason(rejected)).isEqualTo("permanent_failure");
    assertThat(sent).containsExactly(rejected);
  }

  @Test
  void alApagarTerminaLoQueTieneEnCursoYNoReclamaMas() throws Exception {
    UUID first = db.delivery(tenant, endpoint, 0);
    CountDownLatch started = new CountDownLatch(1);
    WorkerPool pool =
        db.pool(
            "apagado",
            props(1, LEASE, 14),
            webhook -> {
              started.countDown();
              Thread.sleep(700);
              return SendResult.succeeded(200);
            });
    pool.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

    pool.stop();

    assertThat(db.status(first)).isEqualTo("succeeded");
    UUID second = db.delivery(tenant, endpoint, 0);
    Thread.sleep(500);
    assertThat(db.status(second)).isEqualTo("pending");
  }

  /** Bloquea hasta {@code release} (o para siempre si es nulo) y después responde 200. */
  private static DeliverySender blockingSender(CountDownLatch started, CountDownLatch release) {
    return webhook -> {
      started.countDown();
      (release == null ? new CountDownLatch(1) : release).await();
      return SendResult.succeeded(200);
    };
  }

  /**
   * Una entrega que ya hizo {@code attempts} intentos en este ciclo, el último abandonado por un
   * worker caído, con el lease vencido.
   */
  private UUID abandonedAfter(int attempts) {
    UUID delivery = db.delivery(tenant, endpoint, 0);
    db.jdbc.update(
        "UPDATE deliveries SET status = 'in_flight', attempt_count = ?, cycle_attempt_count = ?,"
            + " available_at = now() - interval '1 second' WHERE id = ?",
        attempts,
        attempts,
        delivery);
    for (int n = 1; n < attempts; n++) {
      db.jdbc.update(
          "INSERT INTO delivery_attempts (tenant_id, delivery_id, attempt_number, outcome,"
              + " finished_at) VALUES (?, ?, ?, 'retryable_failure', now())",
          tenant,
          delivery,
          n);
    }
    db.jdbc.update(
        "INSERT INTO delivery_attempts (tenant_id, delivery_id, attempt_number) VALUES (?, ?, ?)",
        tenant,
        delivery,
        attempts);
    return delivery;
  }
}
