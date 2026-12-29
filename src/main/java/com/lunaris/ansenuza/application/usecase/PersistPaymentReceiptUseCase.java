package com.lunaris.ansenuza.application.usecase;

import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.domain.repository.ReservationEventRepository;
import com.lunaris.ansenuza.domain.model.ReservationEvent;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.lunaris.ansenuza.shared.PhoneUtils;

/** Persiste el comprobante en una transacción corta, sin llamadas de red externas. */
@Service
@RequiredArgsConstructor
@Slf4j
public class PersistPaymentReceiptUseCase {

    private final PassengerRepository passengerRepository;
    private final ReservationRepository reservationRepository;
    private final ReservationEventRepository reservationEventRepository;

    @Transactional
    public void execute(String phoneNumber, String receiptUrl) {
        execute(phoneNumber, receiptUrl, ReceiptTarget.UNSPECIFIED);
    }

    @Transactional
    public void execute(String phoneNumber, String receiptUrl, ReceiptTarget target) {
        Optional<Passenger> passenger = passengerRepository.findByPhone(phoneNumber)
                .or(() -> passengerRepository.findByPhone(PhoneUtils.normalizeArgentinePhone(phoneNumber)));
        if (passenger.isEmpty()) {
            log.warn("[Bot Webhook] No existe ningún pasajero registrado con el teléfono: {}",
                    phoneNumber);
            return;
        }

        Optional<Reservation> pending = target.resolve(reservationRepository
                .findByPassengerOrderByTravelDateAscDepartureScheduleAscCreatedAtDesc(passenger.get()));
        if (pending.isEmpty()) {
            log.warn("[Bot Webhook] No se encontró ninguna reserva en PENDING_PAYMENT para el teléfono: {}",
                    phoneNumber);
            return;
        }

        link(pending.get(), receiptUrl, "PASSENGER_WHATSAPP");
    }

    @Transactional
    public void executeForWeb(String phone, String receiptUrl, ReceiptTarget target) {
        Passenger owner = passengerRepository.findByPhone(phone)
                .orElseThrow(() -> new DomainValidationException("Pasajero inexistente."));
        var selected = target.resolve(reservationRepository
                .findByPassengerOrderByTravelDateAscDepartureScheduleAscCreatedAtDesc(owner))
                .orElseThrow(() -> new DomainValidationException("La reserva ya no está pendiente."));
        link(selected, receiptUrl, "PASSENGER_WEB");
    }

    private void link(Reservation selected, String receiptUrl, String triggeredBy) {
        String groupCode = com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount.groupCode(selected);
        List<Reservation> group = groupCode.startsWith("UUID:") ? List.of(selected)
                : reservationRepository.findReservationGroupForUpdate(groupCode);
        if (group.isEmpty()) group = List.of(selected);
        if (group.stream().noneMatch(leg -> java.util.Objects.equals(leg.getId(), selected.getId()))
                || group.stream().anyMatch(leg -> leg.getPassenger() == null || selected.getPassenger() == null
                || !java.util.Objects.equals(leg.getPassenger().getId(), selected.getPassenger().getId()))) {
            throw new DomainValidationException("El grupo no corresponde al pasajero seleccionado.");
        }
        if (reservationRepository.existsActiveReceiptInAnotherGroup(receiptUrl, groupCode)) {
            throw new DomainValidationException(
                    "El comprobante ya está vinculado a otra reserva activa.");
        }
        group.forEach(reservation -> {
            reservation.setPaymentReceiptUrl(receiptUrl);
            reservation.setPaymentVerified(false);
            reservation.setStatus("PAYMENT_RECEIVED");
            reservation.setPaymentExpiresAt(null);
        });
        reservationRepository.saveAllAndFlush(group);
        group.forEach(reservation -> reservationEventRepository.save(ReservationEvent.builder()
                .reservationId(reservation.getId())
                .eventType("PAYMENT_RECEIPT_LINKED")
                .description("Comprobante recibido; pago pendiente de verificación.")
                .triggeredBy(triggeredBy)
                .build()));
        log.info("[Bot Webhook] Comprobante enlazado con éxito para código: {}",
                selected.getReservationCode());
    }

    @Transactional
    public void executeByReservationCode(String reservationCode, String receiptUrl,
            String triggeredBy) {
        Reservation selected = reservationRepository.findByReservationCodeForUpdate(reservationCode)
                .orElseThrow(() -> new DomainValidationException("La reserva indicada no existe."));
        link(selected, receiptUrl, triggeredBy);
    }

    @Transactional
    public void executeByReservationCodeOwnedBy(String reservationCode, String receiptUrl,
            String triggeredBy, String authenticatedPhone) {
        Reservation selected = reservationRepository.findByReservationCodeForUpdate(reservationCode)
                .orElseThrow(() -> new DomainValidationException("La reserva indicada no existe."));
        String ownerPhone = selected.getPassenger() == null
                ? null : selected.getPassenger().getPhone();
        if (ownerPhone == null || !PhoneUtils.normalizeArgentinePhone(ownerPhone).equals(
                PhoneUtils.normalizeArgentinePhone(authenticatedPhone))) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "La reserva no pertenece al pasajero autenticado.");
        }
        link(selected, receiptUrl, triggeredBy);
    }
}
