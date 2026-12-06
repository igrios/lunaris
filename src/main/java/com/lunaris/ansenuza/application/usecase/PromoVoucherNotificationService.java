package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.application.port.MessagingPort;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
@Slf4j
public class PromoVoucherNotificationService {
    private final MessagingPort messaging;
    private final String template;

    public PromoVoucherNotificationService(MessagingPort messaging,
            @Value("${lunaris.promo.whatsapp-template:}") String template) {
        this.messaging = messaging;
        this.template = template.strip();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void notifyAssignee(PromoVoucherService.Assigned event) {
        if (template.isBlank()) {
            log.warn("Promo {} guardada sin aviso automático: falta configurar la plantilla.", event.number());
            return;
        }
        try {
            messaging.sendTemplate(event.phone(), template, List.of(
                    normalized(event.firstName()), event.number(), normalized(event.reason()),
                    event.amount().toPlainString()), sent -> {
                        if (!sent) log.warn("WhatsApp rechazó el aviso de la promo {}.", event.number());
                    });
        } catch (RuntimeException exception) {
            log.warn("No se pudo despachar el aviso de la promo {}.", event.number(), exception);
        }
    }

    private static String normalized(String parameter) {
        return parameter.replaceAll("\\s+", " ").strip();
    }
}
