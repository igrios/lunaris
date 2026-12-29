package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.service.ReservationService;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.shared.PhoneUtils;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@org.springframework.context.annotation.Import(ManualBookingOperations.class)
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class CreateManualReservationUseCase {
    private final PassengerRepository passengers;
    private final ReservationService reservations;
    private final ManualBookingOperations operations;

    public CreateManualReservationUseCase(PassengerRepository passengers, ReservationService reservations) {
        this(passengers, reservations, null);
    }

    @Transactional
    public List<Reservation> submit(Reservation reservation, String schedule,
            com.lunaris.ansenuza.infrastructure.web.dto.reservation.ManualReservationOptions options,
            boolean permissionSubmitted) {
        options.validateIdentity();
        if (!java.util.Objects.equals(options.getReservationId(), reservation.getId())) {
            throw new DomainValidationException("La identidad de la reserva cambió.");
        }
        reservation.setBookingGroupCode(options.getBookingGroupCode());
        if (reservation.getId() != null) {
            if (options.getDraftId() == null && options.getIdempotencyKey() == null) {
                return execute(reservation, schedule, permissionSubmitted);
            }
            options.initializeIdentity();
            var draft = operations.claim(options);
            var updated = execute(reservation, schedule, permissionSubmitted);
            draft.setContent(null);
            draft.setResultId(reservation.getId());
            return updated;
        }
        if (options.getIdempotencyKey() == null) {
            throw new DomainValidationException("Falta la clave de creación.");
        }
        if (options.getDraftId() == null) options.setDraftId(options.getIdempotencyKey());
        var op = operations.claim(options);
        String hash = operations.fingerprint(reservation, schedule, options);
        if (op.getResultId() != null) return operations.replay(op, hash);
        var saved = execute(reservation, schedule, permissionSubmitted);
        op.setResultId(saved.getFirst().getId());
        op.setRequestHash(hash);
        op.setContent(null);
        return saved;
    }

    @Transactional
    public List<Reservation> execute(Reservation reservation, String returnSchedule) {
        return execute(reservation, returnSchedule, true);
    }

    @Transactional
    public List<Reservation> execute(Reservation reservation, String returnSchedule, boolean permissionSubmitted) {
        Passenger input = reservation.getPassenger();
        if (input == null || input.getFirstName() == null || input.getFirstName().isBlank()
                || input.getLastName() == null || input.getLastName().isBlank()) {
            throw new DomainValidationException("El nombre y apellido del pasajero son obligatorios.");
        }
        String phone = PhoneUtils.normalizeArgentinePhone(input.getPhone());
        if (reservation.hasPaymentReceipt()) reservation.setPaymentVerified(true);
        reservation.synchronizePaymentAndBilling();
        reservations.validateManualReservation(reservation);
        boolean explicitEdit = reservation.getId() != null && reservation.getBookingGroupCode() != null;
        Passenger passenger = explicitEdit ? operations.editOwner(reservation, phone)
                : passengers.findFirstByPhone(phone).orElseGet(Passenger::new);
        if (!explicitEdit) passenger.setPhone(phone);
        passenger.setFirstName(input.getFirstName().trim());
        passenger.setLastName(input.getLastName().trim());
        if (input.getCuil() != null && !input.getCuil().isBlank()) passenger.setCuil(input.getCuil().trim());
        reservation.setPassenger(passengers.saveAndFlush(passenger));
        return reservation.getId() == null
                ? reservations.saveManualReservationFlow(reservation, returnSchedule)
                : reservations.updateManualReservationFlow(reservation, returnSchedule, permissionSubmitted);
    }
}
