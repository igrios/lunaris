package com.lunaris.ansenuza.domain.model.service;

import static org.assertj.core.api.Assertions.*;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class BookingInvoiceAmountTest {
    @Test void countsExplicitRepeatedGroupTotalOnce() {
        assertThat(BookingInvoiceAmount.total(List.of(leg("89000", true), leg("89000", true))))
                .isEqualByComparingTo("89000");
    }
    @Test void keepsCorrectLegAmountsAndExtras() {
        var outbound = leg("44500", false);
        outbound.setExtraAmount(new BigDecimal("1000"));
        assertThat(BookingInvoiceAmount.total(List.of(outbound, leg("44500", false))))
                .isEqualByComparingTo("90000");
    }
    @Test void rejectsInconsistentGroupTotals() {
        assertThatThrownBy(() -> BookingInvoiceAmount.total(List.of(leg("89000", true), leg("44500", false))))
                .isInstanceOf(DomainValidationException.class);
    }
    @Test void keepsTheOriginalOneWayCodeAsBillingPrimaryWhenTheReturnIsReadFirst() {
        var outbound = Reservation.builder().reservationCode("GRUPO").bookingGroupCode("GRUPO").build();
        var returning = Reservation.builder().reservationCode("OTRO-VUELTA").bookingGroupCode("GRUPO").build();
        assertThat(BookingInvoiceAmount.primaryReservation(List.of(returning, outbound), returning)).isSameAs(outbound);
    }

    @Test void blocksFullApprovalWhenOnlyADepositWasRecorded() {
        var reservation = leg("10000", false);
        reservation.setRecognizedPaidAmount(new BigDecimal("4000"));
        assertThatThrownBy(() -> BookingInvoiceAmount.recordApproval(reservation, List.of(reservation)))
                .isInstanceOf(DomainValidationException.class).hasMessageContaining("saldo pendiente");
        assertThat(reservation.getApprovedPaymentAmount()).isNull();

        reservation.setPaymentVerified(true);
        BookingInvoiceAmount.recordApproval(reservation, List.of(reservation));
        assertThat(reservation.getApprovedPaymentAmount()).isEqualByComparingTo("10000");
    }

    private Reservation leg(String amount, boolean groupTotal) {
        return Reservation.builder().amount(new BigDecimal(amount)).amountIsGroupTotal(groupTotal).build();
    }
}
