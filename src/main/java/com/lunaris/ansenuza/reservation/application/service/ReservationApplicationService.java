package com.lunaris.ansenuza.reservation.application.service;

import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.exception.PassengerNotFoundException;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.Role;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationRequest;
import com.lunaris.ansenuza.reservation.application.port.in.ConfirmPaymentUseCase;
import com.lunaris.ansenuza.reservation.application.port.in.CreateReservationUseCase;
import com.lunaris.ansenuza.shared.PhoneUtils;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ReservationApplicationService implements CreateReservationUseCase, ConfirmPaymentUseCase {
    private final PassengerRepository passengers;
    private final com.lunaris.ansenuza.application.usecase.CreateReservationUseCase creation;
    private final com.lunaris.ansenuza.application.usecase.ConfirmPaymentUseCase confirmation;

    @Override
    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Reservation create(CreateReservationRequest request, Authentication actor) {
        boolean operator = isOperator(actor);
        if (!operator && !hasRole(actor, "PASSENGER")) {
            throw new AccessDeniedException("El actor no puede crear reservas.");
        }
        if (request.passengerId() == null) {
            throw new DomainValidationException("Indicá el pasajero de la reserva.");
        }
        var passenger = passengers.findById(request.passengerId())
                .orElseThrow(PassengerNotFoundException::new);
        if (!operator && (passenger.getPhone() == null
                || !PhoneUtils.normalizeArgentinePhone(actor.getName())
                        .equals(PhoneUtils.normalizeArgentinePhone(passenger.getPhone())))) {
            throw new AccessDeniedException("El pasajero indicado no corresponde al actor autenticado.");
        }
        return creation.executeWithSeatCount(request, passenger);
    }

    @Override
    public Reservation confirmPayment(UUID reservationId, boolean receiptVerified, Authentication actor) {
        if (!isOperator(actor)) {
            throw new AccessDeniedException("Solo un administrador u operador puede confirmar pagos.");
        }
        if (!receiptVerified) {
            throw new DomainValidationException("Confirmá explícitamente que verificaste el comprobante.");
        }
        return confirmation.executeManual(reservationId, actor.getName());
    }

    private boolean isOperator(Authentication actor) {
        return hasRole(actor, Role.ADMIN.name()) || hasRole(actor, Role.OPERADOR.name());
    }

    private boolean hasRole(Authentication actor, String role) {
        return actor != null && actor.isAuthenticated() && actor.getAuthorities().stream()
                .anyMatch(authority -> ("ROLE_" + role).equals(authority.getAuthority()));
    }
}
