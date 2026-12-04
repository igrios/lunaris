package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.domain.model.*;
import com.lunaris.ansenuza.domain.repository.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({GetBillingPanelUseCase.class, InvoicePersistenceService.class,
        ConfirmPaymentUseCase.class, IssueInvoiceUseCase.class})
class BillingAuditPersistenceTest {
    @Autowired ReservationRepository reservations;
    @Autowired PassengerRepository passengers;
    @Autowired InvoiceRepository invoices;
    @Autowired GetBillingPanelUseCase panel;
    @Autowired InvoicePersistenceService persistence;
    @Autowired jakarta.persistence.EntityManager entityManager;
    @Autowired ConfirmPaymentUseCase confirmation;
    @Autowired IssueInvoiceUseCase issuing;
    @Autowired ReservationEventRepository events;
    @Autowired WaitingListRepository waitingLists;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.lunaris.ansenuza.domain.model.service.PromotionService promotions;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.lunaris.ansenuza.application.port.MessagingPort messaging;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.lunaris.ansenuza.application.port.InvoiceStoragePort storage;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    ManualReservationNotificationService notifications;

    Reservation leg(String code, boolean requested) {
        var passenger = passengers.saveAndFlush(Passenger.builder().firstName("Auditoria")
                .lastName("Local").phone("5490000000000").build());
        return reservations.saveAndFlush(Reservation.builder().passenger(passenger)
                .reservationCode(code).bookingGroupCode("AUDIT")
                .travelDate(LocalDate.of(2090, 1, 1)).pickupLocality("Origen").destination("Destino")
                .status("CONFIRMED").paymentVerified(true).requiresInvoice(requested)
                .amount(new BigDecimal("79000")).build());
    }
    InvoicePersistenceService.InvoiceData data(Reservation reservation) {
        return new InvoicePersistenceService.InvoiceData(reservation.getId(), "F-AUDIT", "Auditoria Local",
                null, new BigDecimal("158000"), "/audit.pdf");
    }
    @Test void paidGroupWithoutInvoiceRequestIsVisibleWithCompleteAmount() {
        leg("AUDIT-IDA", false); leg("AUDIT-VUELTA", false);
        assertThat(panel.execute().pendientes()).hasSize(1);
        assertThat(panel.execute().pendientes().getFirst().amount()).isEqualByComparingTo("158000");
        assertThat(invoices.count()).isZero();
    }
    @Test void billingAlwaysShowsWholeGroupAndPersistenceMarksEveryLeg() {
        var outbound = leg("AUDIT-IDA", true); var back = leg("AUDIT-VUELTA", false);
        assertThat(panel.execute().pendientes().getFirst().amount()).isEqualByComparingTo("158000");
        persistence.persistUploadedInvoice(data(outbound));
        assertThat(reservations.findById(back.getId()).orElseThrow().isInvoiceIssued()).isTrue();
        // La redirección del navegador abre un contexto de persistencia nuevo.
        entityManager.flush();
        entityManager.clear();
        assertThat(panel.execute().pendientes()).isEmpty();
    }
    @Test void persistenceAllowsDistinctInvoiceRowsForEachLegOfSameGroup() {
        var outbound = leg("AUDIT-IDA", true); var back = leg("AUDIT-VUELTA", true);
        persistence.persistUploadedInvoice(data(outbound));
        persistence.persistUploadedInvoice(data(back));
        assertThat(invoices.count()).isEqualTo(2);
    }

    @Test void agendaPreservesBillingAdjustmentAndBlocksIssuingUntilReconciled() {
        var reservation = pendingLeg("AUDIT-IDA", false);
        persistence.updateBillingAmount(reservation.getId(), new BigDecimal("82000"), false);
        entityManager.flush();
        entityManager.clear();
        var agenda = new com.lunaris.ansenuza.infrastructure.web.controller.AgendaViewController(
                reservations, null, null, confirmation, null, null, waitingLists, null, null, null);

        assertThat(agenda.verifyPayment(reservation.getId()).getStatusCode().is2xxSuccessful()).isTrue();
        entityManager.flush();
        entityManager.clear();

        assertThat(panel.execute().pendientes().getFirst()).satisfies(row -> {
            assertThat(row.amount()).isEqualByComparingTo("82000");
            assertThat(row.approvedAmount()).isEqualByComparingTo("79000");
            assertThat(row.hasAmountMismatch()).isTrue();
        });
        assertThat(events.findAll()).anyMatch(event -> event.getDescription().contains("Diferencia"));
        assertThatThrownBy(() -> issuing.issue(reservation.getId(), new byte[]{1}, new BigDecimal("82000")))
                .hasMessageContaining("no coincide con el pago aprobado");
        org.mockito.Mockito.verifyNoInteractions(storage);
        assertThat(invoices.count()).isZero();
    }

    @Test void sharedRoundTripTotalIsCountedOnceBeforeAndAfterIssuingAndSending() {
        var outbound = pendingLeg("AUDIT-IDA", true);
        var back = pendingLeg("AUDIT-VUELTA", true);
        back.setExtraAmount(new BigDecimal("500"));
        entityManager.flush();
        entityManager.clear();

        confirmation.execute(back.getId());
        entityManager.flush();
        entityManager.clear();
        assertIncome("79500");
        assertThat(reservations.findById(outbound.getId()).orElseThrow().getApprovedPaymentAmount())
                .isEqualByComparingTo("79000");
        assertThat(reservations.findById(back.getId()).orElseThrow().getApprovedPaymentAmount())
                .isEqualByComparingTo("500");

        assertThatThrownBy(() -> issuing.issue(back.getId(), new byte[]{1}, new BigDecimal("79000")))
                .hasMessageContaining("monto declarado del PDF");
        org.mockito.Mockito.verifyNoInteractions(storage);
        org.mockito.Mockito.when(storage.store(org.mockito.ArgumentMatchers.any(byte[].class),
                org.mockito.ArgumentMatchers.anyString())).thenReturn(
                new com.lunaris.ansenuza.application.port.InvoiceStoragePort.StoredInvoice("/audit.pdf", "/audit.pdf"));
        org.mockito.Mockito.when(notifications.invoiceReady(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(true);
        var invoice = issuing.issue(back.getId(), new byte[]{1}, new BigDecimal("79500"));
        assertThat(invoice.getAmount()).isEqualByComparingTo("79500");
        assertThat(invoice.getSentViaWhatsapp()).isTrue();
        entityManager.flush();
        entityManager.clear();
        assertIncome("79500");
        issuing.resend(invoice.getId());
        assertIncome("79500");
        assertThat(invoices.count()).isEqualTo(1);
    }

    @Test void legacyGroupTotalIsCountedOnceWithoutAnApprovalSnapshot() {
        leg("AUDIT-IDA", true).setAmountIsGroupTotal(true);
        leg("AUDIT-VUELTA", true).setAmountIsGroupTotal(true);
        entityManager.flush();
        assertIncome("79000");
    }

    private Reservation pendingLeg(String code, boolean groupTotal) {
        var reservation = leg(code, true);
        reservation.setPaymentVerified(false);
        reservation.setPaymentStatus(PaymentStatus.PENDING);
        reservation.setPaymentConfirmedAt(null);
        reservation.setStatus("PENDING_VERIFICATION");
        reservation.setAmountIsGroupTotal(groupTotal);
        return reservation;
    }

    private void assertIncome(String amount) {
        var billing = panel.execute();
        assertThat(billing.ingresoHoy()).isEqualByComparingTo(amount);
        assertThat(billing.ingresoMes()).isEqualByComparingTo(amount);
    }

    @Test void issuedInvoiceExcludesLegacySpecialGroupEvenWithoutUpdatedFlags() {
        var outbound = leg("ESP-C60C259A7-IDA", true);
        outbound.setBookingGroupCode("ESP-C60C259A7");
        var back = leg("ESP-C60C259A7-VUELTA", true);
        back.setBookingGroupCode(null);
        invoices.saveAndFlush(Invoice.builder().reservationId(back.getId())
                .invoiceNumber("0001-123").amount(new BigDecimal("158000"))
                .sentViaWhatsapp(false).build());
        var pending = leg("ESP-C60C259A70", true);
        pending.setBookingGroupCode("ESP-C60C259A70");
        entityManager.flush();
        entityManager.clear();

        assertThat(reservations.findPendingInvoiceReservations())
                .extracting(Reservation::getId).containsExactly(pending.getId());
        assertThat(panel.execute().pendientes()).extracting(row -> row.reservationCode())
                .containsExactly("ESP-C60C259A70");
        assertThat(panel.execute().emitidas()).hasSize(1);
    }

    @Test void issuedMarkerOnOneLegExcludesWholeGroupWithoutInvoiceRecord() {
        var outbound = leg("AUDIT-IDA", true);
        leg("AUDIT-VUELTA", true);
        outbound.setInvoiceIssued(true);
        entityManager.flush();
        entityManager.clear();

        assertThat(reservations.findPendingInvoiceReservations()).isEmpty();
        assertThat(panel.execute().pendientes()).isEmpty();
    }

    @Test void individualWithIssuedInvoiceIsNotPendingRegardlessOfDelivery() {
        var individual = leg("INDIVIDUAL", true);
        individual.setBookingGroupCode(null);
        invoices.saveAndFlush(Invoice.builder().reservationId(individual.getId())
                .invoiceNumber("0001-124").amount(new BigDecimal("79000"))
                .sentViaWhatsapp(false).build());
        entityManager.flush();
        entityManager.clear();

        assertThat(reservations.findPendingInvoiceReservations()).isEmpty();
        assertThat(panel.execute().pendientes()).isEmpty();
        assertThat(panel.execute().emitidas()).hasSize(1);
    }
}
