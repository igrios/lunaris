package com.lunaris.ansenuza.application.usecase;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.lunaris.ansenuza.application.port.MessagingPort;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class PromoVoucherNotificationServiceTest {
    private final MessagingPort messaging = mock(MessagingPort.class);
    private final PromoVoucherService.Assigned assignment = new PromoVoucherService.Assigned(
            "LUN-PROMO-000001", "5493511234567", "Ana", "Concurso\nDiciembre", new BigDecimal("15000.00"));

    @Test
    void sendsConfiguredTemplateWithBenefitData() {
        new PromoVoucherNotificationService(messaging, "beneficio_asignado").notifyAssignee(assignment);

        verify(messaging).sendTemplate(eq("5493511234567"), eq("beneficio_asignado"),
                eq(List.of("Ana", "LUN-PROMO-000001", "Concurso Diciembre", "15000.00")), any());
    }

    @Test
    void leavesDeliveryDisabledUntilAnApprovedTemplateIsConfigured() {
        new PromoVoucherNotificationService(messaging, "").notifyAssignee(assignment);
        verifyNoInteractions(messaging);
    }
}
