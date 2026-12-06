package com.lunaris.ansenuza.reservation.application.port.in;

import com.lunaris.ansenuza.domain.model.Reservation;
import java.util.UUID;
import org.springframework.security.core.Authentication;

public interface ConfirmPaymentUseCase {
    Reservation confirmPayment(UUID reservationId, boolean receiptVerified, Authentication actor);
}
