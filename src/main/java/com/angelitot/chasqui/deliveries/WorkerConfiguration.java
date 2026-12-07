package com.angelitot.chasqui.deliveries;

import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** Arma la cola y, si {@code chasqui.worker.enabled=true}, los workers de esta instancia. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WorkerProperties.class)
class WorkerConfiguration {

  /**
   * Reloj de la JVM: mide duraciones y agenda el barrido. Leases y esperas usan now() de
   * PostgreSQL.
   */
  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  DeliveryQueue deliveryQueue(
      NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions) {
    return new DeliveryQueue(jdbc, transactions);
  }

  @Bean
  @ConditionalOnProperty(prefix = "chasqui.worker", name = "habilitado", havingValue = "true")
  WorkerPool workerPool(
      WorkerProperties properties,
      DeliveryQueue queue,
      ObjectProvider<DeliverySender> sender,
      Clock clock,
      MeterRegistry registry) {
    DeliverySender delivery = sender.getIfAvailable();
    if (delivery == null) {
      throw new IllegalStateException(
          "chasqui.worker.enabled=true requiere un DeliverySender; todavía no hay cliente HTTP"
              + " real");
    }
    return new WorkerPool(instanceName(), properties, queue, delivery, clock, registry);
  }

  private static String instanceName() {
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return "local";
    }
  }
}
