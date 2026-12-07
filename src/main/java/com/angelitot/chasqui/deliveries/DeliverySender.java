package com.angelitot.chasqui.deliveries;

/**
 * Puerto de salida: envía un intento y lo clasifica. La implementación real (HTTP firmado, con
 * protección anti-SSRF) debe terminar dentro de {@link WorkerProperties#attemptTimeout()}.
 */
@FunctionalInterface
public interface DeliverySender {

  /**
   * Envía el webhook. Si el hilo se interrumpe (apagado que supera su tope), lanza {@link
   * InterruptedException} y el intento no se registra: lo recupera el vencimiento del lease.
   */
  SendResult send(OutgoingWebhook webhook) throws InterruptedException;
}
