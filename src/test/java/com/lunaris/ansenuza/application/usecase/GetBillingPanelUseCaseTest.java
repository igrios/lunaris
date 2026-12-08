package com.lunaris.ansenuza.application.usecase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Invoice;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.TripCategory;
import com.lunaris.ansenuza.domain.model.TripType;
import com.lunaris.ansenuza.domain.repository.InvoiceRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class GetBillingPanelUseCaseTest {

    @Test
    void pendingGroupWithRepeatedTotalShows89000OnlyOnce() {
        var reservations = mock(ReservationRepository.class);
        var invoices = mock(InvoiceRepository.class);
        var outbound = Reservation.builder().reservationCode("A").bookingGroupCode("GROUP")
                .amount(new BigDecimal("89000")).amountIsGroupTotal(true).build();
        var returned = Reservation.builder().reservationCode("B").bookingGroupCode("GROUP")
                .amount(new BigDecimal("89000")).amountIsGroupTotal(true).build();
        when(reservations.findPendingInvoiceReservations()).thenReturn(List.of(outbound, returned));
        var panel = new GetBillingPanelUseCase(reservations, invoices).execute();
        assertEquals(1, panel.pendientes().size());
        org.assertj.core.api.Assertions.assertThat(panel.pendientes().getFirst().amount())
                .isEqualByComparingTo("89000");
    }

    @Test
    void pendingInvoicesComeFromPaidRequiredAndNotYetIssuedRepositoryQuery() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        InvoiceRepository invoices = mock(InvoiceRepository.class);
        Reservation pending = Reservation.builder()
                .passenger(Passenger.builder().firstName("Ana").lastName("Pérez")
                        .phone("543511111111").build())
                .reservationCode("BRI-COR-001")
                .pickupLocality("San Guillermo")
                .destination("Córdoba")
                .travelDate(LocalDate.of(2026, 8, 10))
                .amount(new BigDecimal("50500"))
                .paymentVerified(true)
                .requiresInvoice(true)
                .build();
        when(reservations.findPendingInvoiceReservations()).thenReturn(List.of(pending));
        when(invoices.findAllIssuedWithReservation()).thenReturn(List.of());

        var panel = new GetBillingPanelUseCase(reservations, invoices).execute();

        assertEquals(1, panel.pendientes().size());
        assertEquals("BRI-COR-001", panel.pendientes().getFirst().reservationCode());
        assertEquals(new BigDecimal("50500"), panel.pendientes().getFirst().amount());
        verify(reservations).findPendingInvoiceReservations();
        verify(invoices).findAllIssuedWithReservation();
    }

    @Test
    void pendingInvoicesConsolidateOutboundAndReturnLegs() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        InvoiceRepository invoices = mock(InvoiceRepository.class);
        Passenger passenger = Passenger.builder().firstName("Ana").lastName("Pérez")
                .phone("543511111111").build();
        Reservation outbound = Reservation.builder()
                .passenger(passenger)
                .reservationCode("LUN-001-IDA")
                .pickupLocality("San Guillermo")
                .destination("Córdoba")
                .travelDate(LocalDate.of(2026, 8, 10))
                .amount(new BigDecimal("52500"))
                .paymentVerified(true)
                .requiresInvoice(true)
                .build();
        Reservation returnLeg = Reservation.builder()
                .passenger(passenger)
                .reservationCode("LUN-001-VUELTA")
                .pickupLocality("Córdoba")
                .destination("San Guillermo")
                .travelDate(LocalDate.of(2026, 8, 12))
                .amount(new BigDecimal("52500"))
                .paymentVerified(true)
                .requiresInvoice(true)
                .build();
        when(reservations.findPendingInvoiceReservations())
                .thenReturn(List.of(outbound, returnLeg));
        when(reservations.findReservationGroup("LUN-001"))
                .thenReturn(List.of(outbound, returnLeg));
        when(invoices.findAllIssuedWithReservation()).thenReturn(List.of());

        var panel = new GetBillingPanelUseCase(reservations, invoices).execute();

        assertEquals(1, panel.pendientes().size());
        var row = panel.pendientes().getFirst();
        assertEquals("LUN-001", row.reservationCode());
        assertEquals(LocalDate.of(2026, 8, 10), row.travelDate());
        assertEquals(new BigDecimal("105000"), row.amount());
        assertEquals(true, row.route().contains("Ida y Vuelta"));
    }

    @Test
    void pendingSpecialGroupWithUndatedPrimaryUsesReturnDateForMonthlyFilter() {
        var reservations = mock(ReservationRepository.class);
        var invoices = mock(InvoiceRepository.class);
        var outbound = Reservation.builder().id(UUID.randomUUID()).reservationCode("ESP-2F3D4DA53-IDA")
                .tripCategory(TripCategory.SPECIAL).tripType(TripType.OPEN_RETURN)
                .travelStatus(Reservation.TravelStatus.OPEN_RETURN)
                .createdAt(LocalDateTime.of(2026, 11, 30, 23, 45))
                .amount(new BigDecimal("50000")).paymentVerified(true).requiresInvoice(true).build();
        var returned = Reservation.builder().reservationCode("ESP-2F3D4DA53-VUELTA")
                .tripCategory(TripCategory.SPECIAL).travelDate(LocalDate.of(2026, 12, 10))
                .amount(new BigDecimal("50000")).paymentVerified(true).requiresInvoice(true).build();
        var cancelled = Reservation.builder().bookingGroupCode("ESP-2F3D4DA53")
                .travelStatus(Reservation.TravelStatus.CANCELED).travelDate(LocalDate.of(2026, 11, 20)).build();
        when(reservations.findPendingInvoiceReservations()).thenReturn(List.of(outbound, returned));
        when(reservations.findReservationGroup("ESP-2F3D4DA53")).thenReturn(List.of(outbound, cancelled, returned));

        var panel = new GetBillingPanelUseCase(reservations, invoices).execute();

        assertEquals(1, panel.pendientes().size());
        var row = panel.pendientes().getFirst();
        assertEquals(outbound.getId(), row.reservationId());
        assertEquals(LocalDate.of(2026, 12, 10), row.travelDate());
        assertEquals("2026-12", YearMonth.from(row.travelDate()).toString());
    }

    @Test
    void pendingGroupWithoutTravelDatesUsesPrimaryCreationDateInCordoba() {
        var reservations = mock(ReservationRepository.class);
        var invoices = mock(InvoiceRepository.class);
        var outbound = Reservation.builder().reservationCode("ESP-002-IDA")
                .createdAt(LocalDateTime.of(2026, 11, 30, 23, 45))
                .amount(new BigDecimal("50000")).paymentVerified(true).build();
        var returned = Reservation.builder().reservationCode("ESP-002-VUELTA")
                .createdAt(LocalDateTime.of(2026, 12, 1, 0, 15))
                .amount(new BigDecimal("50000")).paymentVerified(true).build();
        when(reservations.findPendingInvoiceReservations()).thenReturn(List.of(outbound, returned));

        var panel = new GetBillingPanelUseCase(reservations, invoices).execute();

        assertEquals(LocalDate.of(2026, 11, 30), panel.pendientes().getFirst().travelDate());
    }

    @Test
    void pendingOutboundWithoutPassengerLinkRemainsVisible() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        InvoiceRepository invoices = mock(InvoiceRepository.class);
        Reservation outbound = Reservation.builder()
                .reservationCode("LUN-002-IDA")
                .pickupLocality("Morteros")
                .destination("Córdoba")
                .travelDate(LocalDate.of(2026, 8, 15))
                .amount(new BigDecimal("10000"))
                .paymentVerified(true)
                .requiresInvoice(true)
                .build();
        when(reservations.findPendingInvoiceReservations()).thenReturn(List.of(outbound));
        when(reservations.findReservationGroup("LUN-002")).thenReturn(List.of(outbound));
        when(invoices.findAllIssuedWithReservation()).thenReturn(List.of());

        var panel = new GetBillingPanelUseCase(reservations, invoices).execute();

        assertEquals(1, panel.pendientes().size());
        assertEquals("LUN-002", panel.pendientes().getFirst().reservationCode());
        assertEquals("Pasajero sin vincular", panel.pendientes().getFirst().passengerName());
    }

    @Test
    void cancelledPaidInvoiceRemainsVisibleAsRefundedToWallet() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        InvoiceRepository invoices = mock(InvoiceRepository.class);
        Reservation cancelled = Reservation.builder()
                .id(UUID.randomUUID())
                .status("CANCELLED")
                .paymentVerified(true)
                .build();
        Invoice invoice = Invoice.builder()
                .id(UUID.randomUUID())
                .reservation(cancelled)
                .invoiceNumber("F-2026-00001")
                .amount(new BigDecimal("99000"))
                .sentViaWhatsapp(true)
                .build();
        when(reservations.findPendingInvoiceReservations()).thenReturn(List.of());
        when(invoices.findAllIssuedWithReservation()).thenReturn(List.of(invoice));

        var panel = new GetBillingPanelUseCase(reservations, invoices).execute();

        assertEquals(1, panel.emitidas().size());
        assertEquals("CANCELLED", panel.emitidas().getFirst().reservationStatus());
        assertEquals(true, panel.emitidas().getFirst().refundedToWallet());
    }
}
