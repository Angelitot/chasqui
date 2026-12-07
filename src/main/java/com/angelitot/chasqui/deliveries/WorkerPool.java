package com.angelitot.chasqui.deliveries;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Los workers de una instancia (ADR 0006). Un hilo despachador barre, reclama y reparte; un pool
 * fijo de {@code concurrency} hilos envía. Nunca se reclaman más entregas que workers libres
 * (invariante 6): el lease empieza a correr al reclamar.
 *
 * <p>Apagado ordenado: deja de reclamar y espera los envíos en curso hasta {@code shutdownTimeout}.
 * Lo que no termine a tiempo se interrumpe sin registrar resultado y lo recupera el vencimiento del
 * lease.
 */
public class WorkerPool implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(WorkerPool.class);

  private final String name;
  private final WorkerProperties properties;
  private final DeliveryQueue queue;
  private final DeliveryWorker worker;
  private final Clock clock;
  private final WorkerMetrics metrics;
  private final Semaphore freeWorkers;

  private volatile boolean running;
  private volatile CountDownLatch stopSignal = new CountDownLatch(0);
  private Thread dispatcher;
  private ExecutorService senders;
  private Instant nextSweep = Instant.MIN;

  public WorkerPool(
      String name,
      WorkerProperties properties,
      DeliveryQueue queue,
      DeliverySender sender,
      Clock clock,
      MeterRegistry registry) {
    this.name = name;
    this.properties = properties;
    this.queue = queue;
    this.clock = clock;
    this.metrics = new WorkerMetrics(registry);
    this.worker =
        new DeliveryWorker(queue, sender, RetryPolicy.from(properties), properties, clock, metrics);
    this.freeWorkers = new Semaphore(properties.concurrency());
  }

  @Override
  public synchronized void start() {
    if (running) {
      return;
    }
    running = true;
    stopSignal = new CountDownLatch(1);
    senders =
        Executors.newFixedThreadPool(properties.concurrency(), threads("chasqui-worker-" + name));
    dispatcher = threads("chasqui-dispatcher-" + name).newThread(this::dispatchLoop);
    dispatcher.start();
    log.info(
        "Workers iniciados: instancia={} concurrencia={} lease={}",
        name,
        properties.concurrency(),
        properties.lease());
  }

  /** Apagado ordenado: termina lo que tiene en curso, hasta {@code shutdownTimeout}. */
  @Override
  public synchronized void stop() {
    if (!running) {
      return;
    }
    running = false;
    stopSignal.countDown();
    joinDispatcher();
    senders.shutdown();
    try {
      if (!senders.awaitTermination(
          properties.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
        List<Runnable> pending = senders.shutdownNow();
        log.warn(
            "Apagado: envíos sin terminar tras {}; los recupera el lease ({} sin empezar)",
            properties.shutdownTimeout(),
            pending.size());
      }
    } catch (InterruptedException e) {
      senders.shutdownNow();
      Thread.currentThread().interrupt();
    }
    log.info("Workers detenidos: instancia={}", name);
  }

  /** Detención abrupta, como la caída del proceso: nada de lo que está en curso se registra. */
  synchronized void kill() {
    running = false;
    stopSignal.countDown();
    if (dispatcher != null) {
      dispatcher.interrupt();
    }
    if (senders != null) {
      senders.shutdownNow();
    }
    joinDispatcher();
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  private void dispatchLoop() {
    while (running) {
      try {
        sweepIfDue();
        int free = freeWorkers.availablePermits();
        if (free == 0) {
          waitForFreeWorker();
          continue;
        }
        Instant claimedAt = clock.instant();
        List<ClaimedDelivery> claimed =
            queue.claim(free + 1, properties.lease(), properties.maxAttempts());
        // Solo este hilo toma permisos: los que vio libres siguen libres y esto no espera.
        freeWorkers.acquireUninterruptibly(Math.min(claimed.size(), free));
        metrics.claimed(claimed.size());
        for (ClaimedDelivery delivery : claimed) {
          submit(delivery, claimedAt);
        }
        if (claimed.size() < free) {
          idle();
        }
      } catch (RuntimeException e) {
        log.warn("Fallo en el ciclo de reclamo; se reintenta en {}", properties.pollInterval(), e);
        idle();
      }
    }
  }

  private void submit(ClaimedDelivery delivery, Instant claimedAt) {
    try {
      senders.execute(
          () -> {
            try {
              worker.process(delivery, claimedAt);
            } catch (RuntimeException e) {
              log.error("Error al procesar la entrega; la recupera el lease", e);
            } finally {
              freeWorkers.release();
            }
          });
    } catch (RejectedExecutionException e) {
      // Apagado en curso: la entrega queda reclamada y la recupera el lease.
      freeWorkers.release();
    }
  }

  private void sweepIfDue() {
    Instant now = clock.instant();
    if (now.isBefore(nextSweep)) {
      return;
    }
    nextSweep = now.plus(properties.pollInterval());
    int swept = queue.sweepExhausted(properties.maxAttempts());
    if (swept > 0) {
      metrics.swept(swept);
      log.info("Barrido: {} entregas pasaron a dead por agotar el presupuesto", swept);
    }
  }

  private void waitForFreeWorker() {
    try {
      if (freeWorkers.tryAcquire(properties.pollInterval().toMillis(), TimeUnit.MILLISECONDS)) {
        freeWorkers.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      running = false;
    }
  }

  private void idle() {
    try {
      stopSignal.await(properties.pollInterval().toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      running = false;
    }
  }

  private void joinDispatcher() {
    if (dispatcher == null) {
      return;
    }
    try {
      dispatcher.join(
          properties.shutdownTimeout().toMillis() + properties.pollInterval().toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static ThreadFactory threads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }
}
