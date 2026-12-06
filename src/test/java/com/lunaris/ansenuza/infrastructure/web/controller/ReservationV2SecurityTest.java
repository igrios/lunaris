package com.lunaris.ansenuza.infrastructure.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunaris.ansenuza.application.usecase.ConfirmPaymentUseCase;
import com.lunaris.ansenuza.application.usecase.CreateReservationUseCase;
import com.lunaris.ansenuza.application.usecase.InquiryService;
import com.lunaris.ansenuza.application.usecase.PassengerOtpService;
import com.lunaris.ansenuza.domain.exception.SeatCapacityExceededException;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.service.ReservationService;
import com.lunaris.ansenuza.domain.repository.AccountRepository;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.infrastructure.config.PassengerBearerAuthenticationFilter;
import com.lunaris.ansenuza.infrastructure.config.SecurityConfig;
import com.lunaris.ansenuza.reservation.application.service.ReservationApplicationService;
import com.lunaris.ansenuza.reservation.infrastructure.adapter.in.web.ReservationController;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@WebMvcTest(ReservationController.class)
@Import({SecurityConfig.class, PassengerBearerAuthenticationFilter.class, ReservationApplicationService.class})
class ReservationV2SecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean PassengerRepository passengers;
    @MockitoBean ReservationRepository reservations;
    @MockitoBean ReservationService reservationService;
    @MockitoBean CreateReservationUseCase creation;
    @MockitoBean ConfirmPaymentUseCase confirmation;
    @MockitoBean PassengerOtpService passengerOtpService;
    @MockitoBean AccountRepository accounts;
    @MockitoBean InquiryService inquiries;

    private final UUID reservationId = UUID.randomUUID();

    @Test
    void rejectsAnonymousApproval() throws Exception {
        mvc.perform(payment(true)).andExpect(status().isUnauthorized());
        verifyNoInteractions(confirmation);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PASSENGER", "CHOFER", "FACTURACION"})
    void rejectsUnauthorizedRoles(String role) throws Exception {
        mvc.perform(payment(true).with(user("actor").roles(role))).andExpect(status().isForbidden());
        verifyNoInteractions(confirmation);
    }

    @Test
    void requiresExplicitVerificationFromOperator() throws Exception {
        mvc.perform(payment(false).with(user("operadora").roles("OPERADOR")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Confirmá explícitamente que verificaste el comprobante."));
        verifyNoInteractions(confirmation);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "OPERADOR"})
    void delegatesManualApprovalWithAuthenticatedActor(String role) throws Exception {
        when(confirmation.executeManual(reservationId, "operadora")).thenReturn(Reservation.builder()
                .id(reservationId).passenger(Passenger.builder().id(UUID.randomUUID()).build())
                .status("CONFIRMED").paymentVerified(true).build());

        mvc.perform(payment(true).with(user("operadora").roles(role)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentVerified").value(true));
        verify(confirmation).executeManual(reservationId, "operadora");
    }

    @Test
    void passengerCannotCreateReservationForSomeoneElse() throws Exception {
        var passenger = Passenger.builder().id(UUID.randomUUID()).phone("543512222222").build();
        when(passengers.findById(passenger.getId())).thenReturn(Optional.of(passenger));

        mvc.perform(create(passenger.getId()).with(user("543511111111").roles("PASSENGER")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(creation);
    }

    @Test
    void passengerCreationUsesCapacityAwareCase() throws Exception {
        var passenger = Passenger.builder().id(UUID.randomUUID()).phone("543512222222").build();
        when(passengers.findById(passenger.getId())).thenReturn(Optional.of(passenger));
        when(creation.executeWithSeatCount(any(), any()))
                .thenThrow(new SeatCapacityExceededException("No quedan plazas."));

        mvc.perform(create(passenger.getId()).with(user("5493512222222").roles("PASSENGER")))
                .andExpect(status().isConflict());
        verify(creation).executeWithSeatCount(
                org.mockito.ArgumentMatchers.argThat(command -> command.passengerCount() == 2),
                org.mockito.ArgumentMatchers.same(passenger));
    }

    private MockHttpServletRequestBuilder payment(boolean verified) {
        return post("/api/v2/reservations/{id}/payment-confirmation", reservationId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"receiptVerified\":" + verified + "}");
    }

    private MockHttpServletRequestBuilder create(UUID passengerId) {
        return post("/api/v2/reservations").contentType(MediaType.APPLICATION_JSON).content("""
                {"passengerId":"%s","travelDate":"2090-01-01","pickupLocality":"Morteros",
                 "pickupAddress":"Mitre 123","destination":"Córdoba","passengerCount":2,
                 "departureSchedule":"08:00","amount":1}
                """.formatted(passengerId));
    }
}
