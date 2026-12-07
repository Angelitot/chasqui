package com.angelitot.chasqui.deliveries;

import com.angelitot.chasqui.EmbeddedPostgresSupport;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * Una base propia, migrada con Flyway, para las pruebas de la cola: así los workers no tocan las
 * entregas que crean otras pruebas en la base compartida. Mismo PostgreSQL real embebido.
 */
final class QueueTestDatabase implements AutoCloseable {

  final HikariDataSource dataSource;
  final JdbcTemplate jdbc;
  final DeliveryQueue queue;
  private final List<WorkerPool> pools = new ArrayList<>();

  private QueueTestDatabase(HikariDataSource dataSource) {
    this.dataSource = dataSource;
    this.jdbc = new JdbcTemplate(dataSource);
    this.queue =
        new DeliveryQueue(
            new NamedParameterJdbcTemplate(dataSource),
            new DataSourceTransactionManager(dataSource));
  }

  /** Crea (o recrea) la base {@code name} y aplica todas las migraciones. */
  static QueueTestDatabase create(String name, int maxConnections) {
    return create(name, maxConnections, null);
  }

  /** Igual, con una sentencia que se ejecuta al abrir cada conexión (por ejemplo, un SET). */
  static QueueTestDatabase create(String name, int maxConnections, String connectionInitSql) {
    return create(EmbeddedPostgresSupport.start(), name, maxConnections, connectionInitSql);
  }

  /** Igual, sobre un PostgreSQL embebido concreto (el benchmark usa uno con fsync activado). */
  static QueueTestDatabase create(
      EmbeddedPostgres pg, String name, int maxConnections, String connectionInitSql) {
    try (Connection connection = pg.getPostgresDatabase().getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
      statement.execute("CREATE DATABASE " + name);
    } catch (SQLException e) {
      throw new IllegalStateException("No se pudo crear la base " + name, e);
    }
    HikariDataSource dataSource = new HikariDataSource();
    dataSource.setJdbcUrl(pg.getJdbcUrl("postgres", name));
    dataSource.setUsername("postgres");
    dataSource.setPassword("postgres");
    dataSource.setMaximumPoolSize(maxConnections);
    dataSource.setPoolName("test-" + name);
    if (connectionInitSql != null) {
      dataSource.setConnectionInitSql(connectionInitSql);
    }
    Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
    return new QueueTestDatabase(dataSource);
  }

  /** Propiedades de prueba: lease y tiempos cortos para no esperar minutos. */
  static WorkerProperties props(int concurrency, Duration lease, int maxAttempts) {
    return new WorkerProperties(
        true,
        concurrency,
        Duration.ofMillis(100),
        Duration.ofSeconds(5),
        lease,
        Duration.ofMillis(Math.max(1, lease.toMillis() / 3)),
        maxAttempts,
        Duration.ofMillis(100),
        Duration.ofMillis(200));
  }

  /** Un pool de workers sobre esta base; {@link #stopPools()} lo detiene al final de la prueba. */
  WorkerPool pool(String name, WorkerProperties properties, DeliverySender sender) {
    return pool(name, properties, sender, new SimpleMeterRegistry());
  }

  WorkerPool pool(
      String name,
      WorkerProperties properties,
      DeliverySender sender,
      SimpleMeterRegistry registry) {
    WorkerPool pool = new WorkerPool(name, properties, queue, sender, Clock.systemUTC(), registry);
    pools.add(pool);
    return pool;
  }

  void stopPools() {
    pools.forEach(WorkerPool::kill);
    pools.clear();
  }

  void reset() {
    stopPools();
    jdbc.execute("TRUNCATE tenants CASCADE");
  }

  UUID tenant() {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Pruebas')", id);
    return id;
  }

  UUID endpoint(UUID tenant, String status) {
    UUID id = UUID.randomUUID();
    String url = "https://receptor.example/" + id;
    if (status.equals("deleted")) {
      jdbc.update(
          "INSERT INTO webhook_endpoints (tenant_id, id, url, status, deleted_at)"
              + " VALUES (?, ?, ?, 'deleted', now())",
          tenant,
          id,
          url);
    } else {
      jdbc.update(
          "INSERT INTO webhook_endpoints (tenant_id, id, url, status) VALUES (?, ?, ?, ?)",
          tenant,
          id,
          url,
          status);
    }
    return id;
  }

  UUID event(UUID tenant) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events (tenant_id, id, event_type, payload, idempotency_key, request_hash)"
            + " VALUES (?, ?, 'order.created', '{\"order_id\": 42}'::jsonb, ?, ?)",
        tenant,
        id,
        "k-" + id,
        new byte[32]);
    return id;
  }

  /** Una entrega pendiente, disponible dentro de {@code delaySeconds} según el reloj de la base. */
  UUID delivery(UUID tenant, UUID endpoint, double delaySeconds) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO deliveries (tenant_id, id, event_id, endpoint_id, available_at)"
            + " VALUES (?, ?, ?, ?, now() + make_interval(secs => ?))",
        tenant,
        id,
        event(tenant),
        endpoint,
        delaySeconds);
    return id;
  }

  /** {@code count} entregas pendientes, una por evento, todas al mismo endpoint. */
  void bulkDeliveries(UUID tenant, UUID endpoint, int count) {
    jdbc.update(
        """
        WITH ev AS (
            INSERT INTO events (tenant_id, id, event_type, payload, idempotency_key, request_hash)
            SELECT ?, gen_random_uuid(), 'bulk.created', '{}'::jsonb, 'k-' || g,
                   decode(repeat('00', 32), 'hex')
            FROM generate_series(1, ?) g
            RETURNING tenant_id, id
        )
        INSERT INTO deliveries (tenant_id, id, event_id, endpoint_id)
        SELECT tenant_id, gen_random_uuid(), id, ? FROM ev
        """,
        tenant,
        count,
        endpoint);
  }

  String status(UUID delivery) {
    return jdbc.queryForObject(
        "SELECT status FROM deliveries WHERE id = ?", String.class, delivery);
  }

  int attemptCount(UUID delivery) {
    return jdbc.queryForObject(
        "SELECT attempt_count FROM deliveries WHERE id = ?", Integer.class, delivery);
  }

  String deadReason(UUID delivery) {
    return jdbc.queryForObject(
        "SELECT dead_reason FROM deliveries WHERE id = ?", String.class, delivery);
  }

  /** Resultados de los intentos, por número de intento. */
  List<String> outcomes(UUID delivery) {
    return jdbc.queryForList(
        "SELECT outcome FROM delivery_attempts WHERE delivery_id = ? ORDER BY attempt_number",
        String.class,
        delivery);
  }

  int countByStatus(String status) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM deliveries WHERE status = ?", Integer.class, status);
  }

  /** Espera activa corta hasta que se cumpla la condición. */
  static void await(Duration timeout, BooleanSupplier condition, String description) {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("No se cumplió a tiempo (" + timeout + "): " + description);
      }
      try {
        Thread.sleep(25);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrumpido esperando: " + description, e);
      }
    }
  }

  @Override
  public void close() {
    stopPools();
    dataSource.close();
  }
}
