package com.angelitot.chasqui.deliveries;

import java.time.Instant;
import java.util.UUID;

/**
 * Lo que hay que enviar en un intento. El cuerpo del mensaje (ADR 0003) y la firma (ADR 0005) los
 * arma el {@link DeliverySender}.
 */
public record OutgoingWebhook(
    UUID tenantId,
    UUID deliveryId,
    int attemptNumber,
    String endpointUrl,
    UUID eventId,
    String eventType,
    Instant eventCreatedAt,
    String payloadJson) {}
