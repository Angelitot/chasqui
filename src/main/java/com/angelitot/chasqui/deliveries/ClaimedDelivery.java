package com.angelitot.chasqui.deliveries;

import java.util.UUID;

/**
 * Una entrega reclamada por esta instancia. {@code attemptNumber} es el token de fencing: el
 * resultado de un fallo solo se aplica si la entrega sigue en ese número (ADR 0006, D1).
 */
record ClaimedDelivery(
    UUID tenantId,
    UUID id,
    UUID eventId,
    UUID endpointId,
    int attemptNumber,
    int cycleAttemptNumber) {}
