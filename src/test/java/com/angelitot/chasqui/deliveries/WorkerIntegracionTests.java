package com.angelitot.chasqui.deliveries;

import static com.angelitot.chasqui.deliveries.QueueTestDatabase.await;
import static org.assertj.core.api.Assertions.assertThat;

import com.angelitot.chasqui.ApiTestBase;
import java.time.Duration;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * La aplicación completa con los workers encendidos y un {@link DeliverySender} falso: el evento
 * aceptado por la API llega al endpoint suscrito. El contexto se cierra al terminar, para que sus
 * workers no sigan tomando entregas de otras pruebas.
 */
@TestPropertySource(
    properties = {"chasqui.worker.enabled=true", "chasqui.worker.poll-interval=100ms"})
@Import(WorkerIntegracionTests.FakeSender.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkerIntegracionTests extends ApiTestBase {

  static final Queue<OutgoingWebhook> SENT = new ConcurrentLinkedQueue<>();

  @TestConfiguration
  static class FakeSender {
    @Bean
    DeliverySender deliverySender() {
      return webhook -> {
        SENT.add(webhook);
        return SendResult.succeeded(200);
      };
    }
  }

  @Autowired WorkerPool workers;

  @Test
  void unEventoAceptadoPorLaApiLlegaAlEndpointSuscrito() {
    assertThat(workers.isRunning()).isTrue();
    TenantFixture tenant = newTenant("Entrega");
    String endpointId = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO webhook_endpoints (tenant_id, id, url) VALUES (?::uuid, ?::uuid, ?)",
        tenant.id(),
        endpointId,
        "https://receptor.example/hooks");
    jdbc.update(
        "INSERT INTO webhook_subscriptions (tenant_id, endpoint_id, event_type)"
            + " VALUES (?::uuid, ?::uuid, 'order.created')",
        tenant.id(),
        endpointId);

    String eventId =
        postJson(
                "/v1/events",
                tenant.key(),
                "{\"type\":\"order.created\",\"data\":{\"order_id\":42}}",
                "Idempotency-Key",
                "k-1")
            .text("id");

    await(
        Duration.ofSeconds(10),
        () -> SENT.stream().anyMatch(w -> w.eventId().toString().equals(eventId)),
        "el envío del evento");
    OutgoingWebhook webhook =
        SENT.stream().filter(w -> w.eventId().toString().equals(eventId)).findFirst().orElseThrow();
    assertThat(webhook.endpointUrl()).isEqualTo("https://receptor.example/hooks");
    assertThat(webhook.eventType()).isEqualTo("order.created");
    assertThat(parse(webhook.payloadJson()).get("order_id").asInt()).isEqualTo(42);
    await(
        Duration.ofSeconds(10),
        () ->
            get("/v1/events/" + eventId, tenant.key())
                    .json()
                    .get("deliveries")
                    .get("succeeded")
                    .asInt()
                == 1,
        "la entrega figura como exitosa");
  }
}
