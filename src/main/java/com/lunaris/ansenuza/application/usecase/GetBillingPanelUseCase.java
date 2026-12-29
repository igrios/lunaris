package com.lunaris.ansenuza.application.usecase;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.LocalDateTime;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Objects;
import org.springframework.stereotype.Service;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Invoice;
import com.lunaris.ansenuza.domain.model.service.CuilCalculator;
import com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount;
import com.lunaris.ansenuza.domain.model.service.ReservationUpdateCapacityService;
import com.lunaris.ansenuza.domain.repository.InvoiceRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.infrastructure.web.dto.billing.BillingPanelView;
import com.lunaris.ansenuza.infrastructure.web.dto.billing.IssuedInvoiceRow;
import com.lunaris.ansenuza.infrastructure.web.dto.billing.PendingInvoiceRow;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class GetBillingPanelUseCase {

    private final ReservationRepository reservationRepository;
    private final InvoiceRepository invoiceRepository;

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public BillingPanelView execute() {
        return execute(YearMonth.from(com.lunaris.ansenuza.shared.ArgentinaTime.today()).toString());
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public BillingPanelView execute(String issuedPeriod) {
        LocalDate today = com.lunaris.ansenuza.shared.ArgentinaTime.today();
        LocalDateTime startOfDay = today.atStartOfDay();
        LocalDateTime startOfTomorrow = today.plusDays(1).atStartOfDay();
        // La métrica sigue la fecha de cobro confirmado, aunque el PDF se emita otro día.
        YearMonth month = "todos".equals(issuedPeriod) ? null : YearMonth.parse(issuedPeriod);
        LocalDateTime start = month == null ? LocalDateTime.of(1, 1, 1, 0, 0) : month.atDay(1).atStartOfDay();
        LocalDateTime end = month == null ? LocalDateTime.of(10000, 1, 1, 0, 0)
                : month.plusMonths(1).atDay(1).atStartOfDay();

        BigDecimal ingresoHoy = reservationRepository.sumConfirmedIncomeBetween(startOfDay, startOfTomorrow);
        long countHoy = reservationRepository.countConfirmedIncomeBetween(startOfDay, startOfTomorrow);
        BigDecimal ingresoMes = reservationRepository.sumConfirmedIncomeBetween(start, end);
        long countMes = reservationRepository.countConfirmedIncomeBetween(start, end);

        List<PendingInvoiceRow> pendientes = consolidatePendingInvoices(
                reservationRepository.findPendingInvoiceReservations());

        return new BillingPanelView(
                ingresoHoy != null ? ingresoHoy : BigDecimal.ZERO,
                countHoy,
                ingresoMes != null ? ingresoMes : BigDecimal.ZERO,
                countMes,
                pendientes,
                invoiceRepository.findAllIssuedWithReservation().stream()
                        .map(this::toIssuedRow)
                        .toList()
        );
    }

    private IssuedInvoiceRow toIssuedRow(Invoice invoice) {
        Reservation reservation = invoice.getReservation();
        String reservationStatus = reservation == null ? null : reservation.getStatus();
        boolean refundedToWallet = reservation != null
                && "CANCELLED".equalsIgnoreCase(reservationStatus)
                && Boolean.TRUE.equals(reservation.getPaymentVerified())
                && invoice.getAmount() != null
                && invoice.getAmount().signum() > 0;
        return new IssuedInvoiceRow(
                invoice.getId(),
                invoice.getInvoiceNumber(),
                invoice.getPassengerName(),
                reservation == null ? null : baseCode(reservation),
                invoice.getPassengerCuil(),
                invoice.getAmount(),
                invoice.getPdfUrl(),
                invoice.getSentViaWhatsapp(),
                invoice.getCreatedAt(),
                reservationStatus,
                refundedToWallet);
    }

    private List<PendingInvoiceRow> consolidatePendingInvoices(List<Reservation> reservations) {
        var groups = new LinkedHashMap<String, List<Reservation>>();
        for (Reservation reservation : reservations) {
            groups.compute(baseCode(reservation), (code, existing) -> {
                var legs = existing == null
                        ? new java.util.ArrayList<Reservation>()
                        : new java.util.ArrayList<>(existing);
                legs.add(reservation);
                return legs;
            });
        }
        groups.replaceAll((code, legs) -> {
            if (code.startsWith("UUID:")) return legs;
            var complete = reservationRepository.findReservationGroup(code);
            return complete.isEmpty() ? legs : complete;
        });
        return groups.values().stream()
                .filter(legs -> legs.stream().noneMatch(Reservation::isInvoiceIssued))
                .map(legs -> legs.stream().filter(ReservationUpdateCapacityService::active).toList())
                .filter(legs -> !legs.isEmpty())
                .map(this::toRow)
                .filter(row -> row.amount().signum() > 0)
                .toList();
    }

    private PendingInvoiceRow toRow(List<Reservation> legs) {
        Reservation primary = BookingInvoiceAmount.primaryReservation(legs, legs.getFirst());
        Passenger passenger = legs.stream()
                .map(Reservation::getPassenger)
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(null);
        String nombre = passenger == null
                ? "Pasajero sin vincular"
                : fullName(passenger);
        String rawDoc = passenger == null ? null : passenger.getCuil();
        String code = baseCode(primary);
        String route = primary.getPickupLocality() + " → " + primary.getDestination();
        if (legs.size() > 1) {
            route += " (Ida y Vuelta)";
        }
        boolean verified = legs.stream().allMatch(Reservation::isPaymentValidatedForBilling);
        var pending = ReservationUpdatePricingService.pending(legs);
        var recognized = BookingInvoiceAmount.total(legs).subtract(pending).max(java.math.BigDecimal.ZERO);
        return new PendingInvoiceRow(
                primary.getId(),
                code,
                nombre,
                passenger == null ? null : passenger.getPhone(),
                rawDoc,
                CuilCalculator.suggestCuil(rawDoc),
                BookingInvoiceAmount.billableAmount(primary, legs),
                resolveTravelDate(primary, legs),
                route,
                verified,
                primary.isBillingPaymentPartial(),
                verified ? BookingInvoiceAmount.approvedAmount(legs) : null,
                recognized, pending
        );
    }

    private LocalDate resolveTravelDate(Reservation primary, List<Reservation> activeLegs) {
        if (primary.getTravelDate() != null) {
            return primary.getTravelDate();
        }
        // createdAt ya se registra como hora local de Córdoba.
        return activeLegs.stream()
                .map(Reservation::getTravelDate)
                .filter(Objects::nonNull)
                .min(LocalDate::compareTo)
                .orElseGet(() -> primary.getCreatedAt() == null ? null : primary.getCreatedAt().toLocalDate());
    }

    private String baseCode(Reservation reservation) {
        return com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount.groupCode(reservation);
    }

    private String fullName(Passenger passenger) {
        String firstName = passenger.getFirstName() == null ? "" : passenger.getFirstName().trim();
        String lastName = passenger.getLastName() == null ? "" : passenger.getLastName().trim();
        String name = (firstName + " " + lastName).trim();
        return name.isBlank() ? "Pasajero sin nombre" : name;
    }

}
