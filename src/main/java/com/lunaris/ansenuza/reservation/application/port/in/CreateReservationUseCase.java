package com.lunaris.ansenuza.reservation.application.port.in;

import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationRequest;
import org.springframework.security.core.Authentication;

public interface CreateReservationUseCase {
    Reservation create(CreateReservationRequest request, Authentication actor);
}
