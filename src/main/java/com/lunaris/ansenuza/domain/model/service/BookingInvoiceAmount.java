package com.lunaris.ansenuza.domain.model.service;

import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;

/** Contrato compartido por la vista de pendientes y la emisión de facturas. */
public final class BookingInvoiceAmount {
    private BookingInvoiceAmount() {}

    public static String groupCode(Reservation reservation) {
        if (reservation.getBookingGroupCode() != null && !reservation.getBookingGroupCode().isBlank()) {
            return reservation.getBookingGroupCode();
        }
        return reservation.getReservationCode() == null ? "UUID:" + reservation.getId()
                : reservation.getReservationCode().replaceFirst("-(IDA|VUELTA)$", "");
    }

    public static Reservation primaryReservation(List<Reservation> legs, Reservation fallback) {
        String code = groupCode(fallback);
        return legs.stream().filter(leg -> code.equals(leg.getReservationCode())).findFirst()
                .orElseGet(() -> legs.stream()
                        .filter(leg -> leg.getReservationCode() != null && leg.getReservationCode().endsWith("-IDA"))
                        .findFirst().orElseGet(() -> legs.stream()
                                .min(Comparator.comparing(Reservation::getReservationCode,
                                        Comparator.nullsLast(Comparator.naturalOrder())))
                                .orElse(fallback)));
    }

    public static BigDecimal billableAmount(Reservation primary, List<Reservation> legs) {
        return primary.getBillingAmount() == null ? total(legs) : primary.getBillingAmount();
    }

    public static BigDecimal total(List<Reservation> legs) {
        var groupAmounts = legs.stream().filter(Reservation::isAmountIsGroupTotal)
                .map(r -> zero(r.getAmount()).stripTrailingZeros()).distinct().toList();
        if (groupAmounts.size() > 1 || (!groupAmounts.isEmpty()
                && legs.stream().anyMatch(r -> !r.isAmountIsGroupTotal()))) {
            throw new DomainValidationException("El grupo tiene importes incompatibles. Revisar el total acordado.");
        }
        BigDecimal base = groupAmounts.isEmpty()
                ? legs.stream().map(r -> zero(r.getAmount())).reduce(BigDecimal.ZERO, BigDecimal::add)
                : groupAmounts.getFirst();
        return base.add(legs.stream().map(r -> zero(r.getExtraAmount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    public static BigDecimal approvedAmount(List<Reservation> legs) {
        if (legs.stream().noneMatch(leg -> leg.getApprovedPaymentAmount() != null)) {
            return total(legs);
        }
        return legs.stream().map(leg -> leg.getApprovedPaymentAmount() == null
                ? zero(leg.getAmount()).add(zero(leg.getExtraAmount()))
                : leg.getApprovedPaymentAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Fija el importe al aprobar y guarda la base compartida en un solo tramo. */
    public static String recordApproval(Reservation primary, List<Reservation> legs) {
        boolean hasUnverifiedLeg = legs.stream().anyMatch(leg -> !leg.isPaymentValidatedForBilling());
        boolean hasRecordedDeposit = legs.stream().anyMatch(leg -> leg.recognizedPayment().signum() > 0);
        if (hasUnverifiedLeg && (primary.isBillingPaymentPartial() || hasRecordedDeposit)) {
            throw new DomainValidationException(
                    "El grupo tiene saldo pendiente. Registrá el pago completo antes de aprobarlo.");
        }
        BigDecimal agreed = total(legs);
        for (Reservation leg : legs) {
            if (leg.getApprovedPaymentAmount() == null || !leg.isPaymentValidatedForBilling()) {
                BigDecimal contribution = leg.isAmountIsGroupTotal() && leg != primary
                        ? zero(leg.getExtraAmount()) : zero(leg.getAmount()).add(zero(leg.getExtraAmount()));
                leg.setApprovedPaymentAmount(contribution);
            }
        }
        BigDecimal approved = approvedAmount(legs);
        BigDecimal billable = primary.getBillingAmount() == null ? agreed : primary.getBillingAmount();
        return "Pago aprobado del grupo: " + approved.toPlainString()
                + ". Monto a facturar: " + billable.toPlainString()
                + (approved.compareTo(billable) == 0 ? "." : ". Diferencia de facturación pendiente de revisión.");
    }

    public static void requireMatchingApproval(BigDecimal amount, List<Reservation> legs) {
        BigDecimal approved = approvedAmount(legs);
        if (amount.compareTo(approved) != 0) {
            throw new DomainValidationException("El monto a facturar (" + amount.toPlainString()
                    + ") no coincide con el pago aprobado (" + approved.toPlainString() + ").");
        }
    }

    private static BigDecimal zero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
