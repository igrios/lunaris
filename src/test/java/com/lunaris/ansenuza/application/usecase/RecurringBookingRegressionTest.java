package com.lunaris.ansenuza.application.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.model.*;
import com.lunaris.ansenuza.domain.model.service.*;
import com.lunaris.ansenuza.domain.repository.*;
import com.lunaris.ansenuza.infrastructure.web.controller.BillingViewController;
import com.lunaris.ansenuza.infrastructure.web.dto.billing.BillingPanelView;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationForm;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.ManualReservationOptions.Operation;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.ui.ExtendedModelMap;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest
@TestPropertySource(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
class RecurringBookingRegressionTest {
    @Autowired EntityManager em;
    @Autowired ReservationRepository reservations;
    @Autowired PassengerRepository passengers;
    @Autowired InvoiceRepository invoices;
    @Autowired ReservationEventRepository events;
    @Autowired AssistedReservationDraftRepository drafts;
    @Autowired ConversationSessionRepository sessions;
    @Autowired ChatMessageRepository messages;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private static final String PHONE = "543511234567";

    private Passenger passenger() {
        return passengers.saveAndFlush(Passenger.builder().firstName("Ana").lastName("Pérez").phone(PHONE).build());
    }

    private Reservation leg(Passenger passenger, String code, LocalDate date) {
        return Reservation.builder().passenger(passenger).reservationCode(code)
                .bookingGroupCode(code.split("-")[0]).pickupLocality("Morteros").destination("Córdoba")
                .travelDate(date).departureSchedule("08:00").status("CONFIRMED")
                .paymentVerified(false).passengerCount(1).amount(BigDecimal.TEN).build();
    }

    private ManualBookingOperations operations() {
        return new ManualBookingOperations(em, reservations);
    }

    private AssistedReservationDraftService service() {
        return new AssistedReservationDraftService(drafts, sessions, messages, passengers,
                new AssistedChatService(sessions, reservations, mock(WhatsAppConversationWindowService.class)),
                json, operations());
    }

    @Test void recurrentPassengerWithPastAndFutureTripsKeepsSeparateDraftsAndExplicitEdit() {
        var p = passenger();
        var date = com.lunaris.ansenuza.shared.ArgentinaTime.today().plusDays(10);
        var g1 = leg(p, "G1", date.minusDays(30));
        var g2 = leg(p, "G2-VUELTA", date);
        g2.setRoundTrip(true);
        g2.setReturnDate(date.plusDays(1));
        var back = leg(p, "G2-IDA", date.plusDays(1));
        var g3 = leg(p, "G3", date.plusDays(5));
        reservations.saveAllAndFlush(List.of(g1, g2, back, g3));
        var service = service();
        var create = service.prefill(PHONE).form();
        assertThat(create.getOperation()).isEqualTo(Operation.CREATE);
        assertThat(create.getReservationId()).isNull();
        assertThat(create.getTravelDate()).isNull();
        service.save(PHONE, create);
        var edit = service.prefill(PHONE, null, g3.getId(), false).form();
        assertThat(edit.getTravelDate()).isEqualTo(g3.getTravelDate());
        assertThat(edit.getBookingGroupCode()).isEqualTo("G3");
        service.save(PHONE, edit);
        em.flush();
        em.clear();
        assertThat(service.openDrafts(PHONE)).containsExactlyInAnyOrder(create.getDraftId(), edit.getDraftId());
        assertThat(service.prefill(PHONE, create.getDraftId(), null, false).form().getReservationId()).isNull();
        assertThat(service.prefill(PHONE, edit.getDraftId(), null, false).form().getReservationId()).isEqualTo(g3.getId());
        assertThat(service.prefill(PHONE, null, g2.getId(), false).form().getReturnDate()).isEqualTo(back.getTravelDate());
        edit.setBookingGroupCode("G2");
        assertThatThrownBy(() -> service.save(PHONE, edit)).isInstanceOf(DomainValidationException.class);
        assertThat(reservations.count()).isEqualTo(4);
        var domain = new ReservationService(reservations, events, passengers, mock(OnboardPassengerUseCase.class));
        var useCase = new CreateManualReservationUseCase(passengers, domain, operations());
        var input = leg(p, "G3", g3.getTravelDate());
        input.setId(g3.getId());
        edit.setBookingGroupCode("G3");
        input.setPassenger(Passenger.builder().firstName("Otra").lastName("Persona").phone("543511234568").build());
        assertThatThrownBy(() -> useCase.submit(input, null, edit, true))
                .isInstanceOf(DomainValidationException.class).hasMessageContaining("pasajero");
        assertThat(passengers.count()).isOne();
    }

    @Test void rejectsEditWithoutIdBeforeCreatingAnything() {
        var edit = new CreateReservationForm();
        edit.setOperation(Operation.EDIT);
        edit.setBookingGroupCode("G2");
        assertThatThrownBy(() -> service().save(PHONE, edit)).isInstanceOf(DomainValidationException.class);
        assertThat(reservations.count()).isZero();
    }

    @Test void replayReturnsOriginalReservationAndRejectsChangedRequest() {
        var p = passenger();
        var domain = new ReservationService(reservations, events, passengers, mock(OnboardPassengerUseCase.class));
        var useCase = new CreateManualReservationUseCase(passengers, domain, operations());
        var options = new CreateReservationForm();
        options.initializeIdentity();
        var date = LocalDate.of(2031, 1, 2);
        var first = useCase.submit(leg(p, "G3", date), null, options, true).getFirst();
        em.flush();
        em.clear();
        var second = useCase.submit(leg(p, "G3", date), null, options, true).getFirst();
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(reservations.count()).isOne();
        assertThatThrownBy(() -> useCase.submit(leg(p, "G3", date.plusDays(1)), null, options, true))
                .isInstanceOf(DomainValidationException.class);
    }

    @Test void ambiguousReceiptDoesNotMutateHistoryAndExplicitIdentifiersMustMatch() {
        var p = passenger();
        var date = LocalDate.of(2027, 1, 2);
        var a = leg(p, "G2-IDA", date);
        var b = leg(p, "G2-VUELTA", date.plusDays(1));
        var c = leg(p, "G3", date.plusDays(2));
        var history = List.of(a, b, c);
        history.forEach(r -> r.setStatus("PENDING_PAYMENT"));
        reservations.saveAllAndFlush(history);
        var receipts = new PersistPaymentReceiptUseCase(passengers, reservations, events);
        assertThatThrownBy(() -> receipts.execute(PHONE, "receipt")).isInstanceOf(ReceiptTarget.SelectionRequired.class);
        assertThat(history).allMatch(r -> r.getPaymentReceiptUrl() == null);
        assertThat(ReceiptTarget.UNSPECIFIED.resolve(List.of(a, b))).contains(a);
        assertThatThrownBy(() -> new ReceiptTarget(c.getId(), "G2", null).resolve(history))
                .isInstanceOf(DomainValidationException.class);
        receipts.execute(PHONE, "receipt", new ReceiptTarget(c.getId(), "G3", "G3"));
        assertThat(c.getPaymentReceiptUrl()).isEqualTo("receipt");
        assertThat(a.getPaymentReceiptUrl()).isNull();
    }

    @Test void pendingMonthUsesPrimaryTravelDateAndPreservesMonthlyIndicators() {
        var p = passenger();
        var date = LocalDate.of(2027, 1, 31);
        var first = leg(p, "G2-VUELTA", date);
        first.setRoundTrip(true);
        first.setTripType(TripType.ROUND_TRIP);
        first.setReturnDate(date.plusDays(1));
        first.setPaymentConfirmedAt(date.atStartOfDay());
        reservations.saveAllAndFlush(List.of(leg(p, "G1", date.minusMonths(1)), first,
                leg(p, "G2-IDA", date.plusDays(1)), leg(p, "G3", date.plusMonths(1))));
        var controller = new BillingViewController(new GetBillingPanelUseCase(reservations, invoices), null, null);
        var model = new ExtendedModelMap();
        controller.panel("2027-01", model);
        var jan = (BillingPanelView) model.get("panel");
        assertThat(jan.pendientes()).singleElement().satisfies(row -> {
            assertThat(row.reservationId()).isEqualTo(first.getId());
            assertThat(row.travelDate()).isEqualTo(date);
        });
        controller.panel("todos", model);
        var all = (BillingPanelView) model.get("panel");
        assertThat(all.pendientes()).hasSize(3);
        assertThat(all.ingresoMes()).isEqualByComparingTo(jan.ingresoMes());
        controller.panel(null, model);
        String current = java.time.YearMonth.from(com.lunaris.ansenuza.shared.ArgentinaTime.today()).toString();
        assertThat(model.get("period")).isEqualTo(current);
        assertThat(model.get("issuedPeriod")).isEqualTo(current);
        assertThat((List<?>) model.get("billingMonths"))
                .hasOnlyElementsOfType(BillingPanelView.MonthOption.class)
                .map(BillingPanelView.MonthOption.class::cast)
                .contains(BillingPanelView.MonthOption.from(current),
                        new BillingPanelView.MonthOption("2026-12", "diciembre 2026"),
                        new BillingPanelView.MonthOption("2027-01", "enero 2027"),
                        new BillingPanelView.MonthOption("2027-02", "febrero 2027"));
        var initial = (BillingPanelView) model.get("panel");
        assertThat(initial.pendientes()).containsExactlyInAnyOrderElementsOf(all.pendientes().stream()
                .filter(row -> row.travelDate().toString().startsWith(current)).toList());

        controller.panel("todos", "2027-01", model);
        var januaryIncome = (BillingPanelView) model.get("panel");
        assertThat(januaryIncome.pendientes()).hasSize(3);
        assertThat(januaryIncome.ingresoMes()).isEqualByComparingTo("10");
        controller.panel("2027-01", "todos", model);
        var allIncome = (BillingPanelView) model.get("panel");
        assertThat(allIncome.pendientes()).isEqualTo(jan.pendientes());
        assertThat(allIncome.ingresoMes()).isEqualByComparingTo("10");
    }

    @Test void issuedInvoicesUseTheirOwnMonthEvenWhenPendingMonthDiffers() {
        var invoiceRepo = mock(InvoiceRepository.class);
        when(invoiceRepo.findAllIssuedWithReservation()).thenReturn(List.of(
                Invoice.builder().invoiceNumber("ENE").createdAt(LocalDate.of(2027, 1, 31).atStartOfDay()).build(),
                Invoice.builder().invoiceNumber("FEB").createdAt(LocalDate.of(2027, 2, 1).atStartOfDay()).build()));
        var controller = new BillingViewController(new GetBillingPanelUseCase(reservations, invoiceRepo), null, null);
        var model = new ExtendedModelMap();
        controller.panel("2027-01", "2027-02", model);
        var panel = (BillingPanelView) model.get("panel");
        assertThat(panel.emitidas()).singleElement().satisfies(row -> assertThat(row.invoiceNumber()).isEqualTo("FEB"));
        controller.panel("2027-01", "todos", model);
        assertThat(((BillingPanelView) model.get("panel")).emitidas()).hasSize(2);
    }

    @Test void sharedBaseWithMissingApprovalIsCountedOnceIncludingExtras() {
        var first = Reservation.builder().amountIsGroupTotal(true).amount(BigDecimal.TEN)
                .approvedPaymentAmount(BigDecimal.TEN).build();
        var back = Reservation.builder().amountIsGroupTotal(true).amount(BigDecimal.TEN)
                .extraAmount(BigDecimal.ONE).build();
        var group = List.of(back, first);
        assertThat(BookingInvoiceAmount.approvedAmount(group)).isEqualByComparingTo("11");
        assertThat(BookingInvoiceAmount.total(group)).isEqualByComparingTo("11");
        first.setPaymentVerified(true);
        back.setPaymentVerified(true);
        BookingInvoiceAmount.recordApproval(back, group);
        assertThat(back.getApprovedPaymentAmount()).isEqualByComparingTo("1");
        assertThat(BookingInvoiceAmount.approvedAmount(group)).isEqualByComparingTo("11");
        first.setApprovedPaymentAmount(null);
        back.setApprovedPaymentAmount(BigDecimal.ONE);
        assertThat(BookingInvoiceAmount.approvedAmount(group)).isEqualByComparingTo("11");
    }
}
