package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

public record ReceiptTarget(UUID reservationId, String bookingGroupCode, String reservationCode) {
    public static final ReceiptTarget UNSPECIFIED = new ReceiptTarget(null, null, null);

    public static class SelectionRequired extends DomainValidationException {
        public SelectionRequired() {
            super("Hay varias reservas pendientes. Indicá el código del viaje para asignar el comprobante.");
        }
    }

    // Los candidatos provienen exclusivamente del pasajero autenticado.
    Optional<Reservation> resolve(List<Reservation> history) {
        var pending = history.stream().filter(r -> "PENDING_PAYMENT".equals(r.getStatus())
                || "PAYMENT_RECEIVED".equals(r.getStatus()) || "PENDING_VERIFICATION".equals(r.getStatus()))
                .filter(r -> reservationId == null || reservationId.equals(r.getId()))
                .filter(r -> bookingGroupCode == null || bookingGroupCode.equals(BookingInvoiceAmount.groupCode(r)))
                .filter(r -> reservationCode == null || reservationCode.equals(r.getReservationCode()))
                .collect(Collectors.groupingBy(BookingInvoiceAmount::groupCode));
        if (pending.size() > 1) throw new SelectionRequired();
        if (pending.isEmpty()) {
            if (!equals(UNSPECIFIED)) throw new DomainValidationException("Reserva pendiente inválida para este pasajero.");
            return Optional.empty();
        }
        var group = pending.values().iterator().next();
        return Optional.of(BookingInvoiceAmount.primaryReservation(group, group.getFirst()));
    }
}
