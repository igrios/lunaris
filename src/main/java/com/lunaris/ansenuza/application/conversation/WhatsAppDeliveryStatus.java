package com.lunaris.ansenuza.application.conversation;

import java.time.Instant;
import java.util.List;

/** Actualización de un envío saliente informada por WhatsApp. */
public record WhatsAppDeliveryStatus(
        String messageId, String status, String recipient, Instant occurredAt, List<Integer> errorCodes) {
    public WhatsAppDeliveryStatus {
        errorCodes = List.copyOf(errorCodes);
    }
}
