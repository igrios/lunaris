package com.lunaris.ansenuza.domain.model.service;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import com.lunaris.ansenuza.application.usecase.OnboardPassengerUseCase;
import com.lunaris.ansenuza.domain.model.Driver;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.ReservationEvent;
import com.lunaris.ansenuza.domain.model.TripType;
import com.lunaris.ansenuza.domain.exception.ReservationAlreadyCompletedException;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationEventRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;

class ReservationServiceTest {

    @Test
    void schedulesManualTimeForWholeGroupAndPartialGroup() {
        for (int returning : new int[]{1, 2}) {
            ReservationRepository repository = mock(ReservationRepository.class);
            ReservationService service = new ReservationService(repository, mock(ReservationEventRepository.class),
                    mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
            Reservation original = reservation("Córdoba", "Morteros");
            original.setId(UUID.randomUUID());
            original.setTravelDate(null);
            original.setTravelStatus(Reservation.TravelStatus.OPEN_RETURN);
            original.setPassengerCount(2);
            original.setFlexibleReturnTime(true);
            original.setBookingGroupCode("TEST-GROUP");
            when(repository.findByIdForUpdate(original.getId())).thenReturn(java.util.Optional.of(original));
            when(repository.saveAndFlush(any(Reservation.class))).thenAnswer(invocation -> invocation.getArgument(0));
            var request = new com.lunaris.ansenuza.infrastructure.web.dto.reservation.ScheduleOpenReturnRequest(
                    LocalDate.of(2027, 1, 10), "custom", "16:45", "  Salida por Terminal  ", returning);

            Reservation scheduled = service.scheduleOpenReturn(original.getId(), request, "Terminal", null);

            assertEquals("16:45 PM", scheduled.getDepartureSchedule());
            assertEquals("Salida por Terminal", scheduled.getReturnTimePreference());
            assertEquals(request.travelDate(), scheduled.getTravelDate());
            assertEquals(Reservation.TravelStatus.PENDING, scheduled.getTravelStatus());
            assertFalse(scheduled.isFlexibleReturnTime());
            assertEquals(returning, scheduled.getPassengerCount());
            if (returning == 1) {
                assertEquals(1, original.getPassengerCount());
                assertEquals(Reservation.TravelStatus.OPEN_RETURN, original.getTravelStatus());
                assertNull(original.getDepartureSchedule());
            }
        }
    }

    @Test
    void rejectsInvalidManualTimesAndSeatCountsBeforeWriting() {
        for (String invalid : new String[]{"24:00", "16:99", "por la tarde", "14:00 PM texto", ""}) {
            org.junit.jupiter.api.Assertions.assertThrows(
                    com.lunaris.ansenuza.domain.exception.DomainValidationException.class,
                    () -> ReservationService.normalizeOpenReturnSchedule(invalid));
        }
        ReservationRepository repository = mock(ReservationRepository.class);
        ReservationService service = new ReservationService(repository, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        Reservation original = reservation("Córdoba", "Morteros");
        original.setId(UUID.randomUUID());
        original.setTravelStatus(Reservation.TravelStatus.OPEN_RETURN);
        when(repository.findByIdForUpdate(original.getId())).thenReturn(java.util.Optional.of(original));
        for (int count : new int[]{0, 2}) {
            var request = new com.lunaris.ansenuza.infrastructure.web.dto.reservation.ScheduleOpenReturnRequest(
                    LocalDate.of(2027, 1, 10), null, "16:45", null, count);
            org.junit.jupiter.api.Assertions.assertThrows(
                    com.lunaris.ansenuza.domain.exception.DomainValidationException.class,
                    () -> service.scheduleOpenReturn(original.getId(), request, null, null));
        }
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.never()).saveAndFlush(any());
    }

    @Test
    void manualCreationClearsCanceledStateAndAppendsAuditWithoutDeletingHistory() {
        var repository = mock(ReservationRepository.class);
        var events = mock(ReservationEventRepository.class);
        when(repository.save(any(Reservation.class))).thenAnswer(call -> call.getArgument(0));
        var service = new ReservationService(repository, events, mock(PassengerRepository.class),
                mock(OnboardPassengerUseCase.class));
        var reservation = Reservation.builder().passenger(Passenger.builder().build())
                .pickupLocality("Morteros").destination("Córdoba").travelDate(LocalDate.of(2030, 1, 1))
                .pickupAddress("Belgrano 100").departureSchedule("08:00")
                .amount(new BigDecimal("89000")).discountAmount(BigDecimal.ZERO)
                .passengerCount(1).status("CANCELLED").travelStatus(Reservation.TravelStatus.CANCELED)
                .returnedPassengerCount(2).paymentExpiresAt(java.time.LocalDateTime.now()).build();
        var saved = service.saveManualReservationFlow(reservation, null).getFirst();
        assertEquals("CONFIRMED", saved.getStatus());
        assertEquals(Reservation.TravelStatus.SCHEDULED, saved.getTravelStatus());
        assertEquals(0, saved.getReturnedPassengerCount());
        assertNull(saved.getPaymentExpiresAt());
        verify(events).save(any(ReservationEvent.class));
        org.mockito.Mockito.verifyNoMoreInteractions(events);
    }

    @Test
    void roundTripLegsInheritInvoiceAndVerifiedPaymentFlags() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        when(reservations.countSequenceByRouteAndDate(
                "Morteros", "Córdoba", LocalDate.of(2026, 8, 10))).thenReturn(0L);
        when(reservations.existsByReservationCode(any())).thenReturn(false);
        when(reservations.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        var notifications = mock(org.springframework.context.ApplicationEventPublisher.class);
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class), null, null, notifications);
        Reservation reservation = Reservation.builder()
                .passenger(Passenger.builder().currentBalance(BigDecimal.ZERO).build())
                .pickupLocality("Morteros")
                .destination("Córdoba")
                .travelDate(LocalDate.of(2026, 8, 10))
                .returnDate(LocalDate.of(2026, 8, 12))
                .roundTrip(true)
                .tripType(TripType.ROUND_TRIP)
                .amount(new BigDecimal("105000.00"))
                .discountAmount(BigDecimal.ZERO)
                .paymentVerified(true)
                .requiresInvoice(true)
                .status("CONFIRMED")
                .build();

        List<Reservation> saved = service.saveReservationFlow(reservation, "17:30");

        var alert = ArgumentCaptor.forClass(com.lunaris.ansenuza.domain.model.OperatorNotification.class);
        verify(notifications).publishEvent(alert.capture());
        assertTrue(alert.getValue().message().contains("105000.00"));
        assertTrue(alert.getValue().message().contains("NUEVA RESERVA REGISTRADA"));
        org.mockito.Mockito.verifyNoMoreInteractions(notifications);
        assertEquals(2, saved.size());
        assertEquals(new BigDecimal("52500.00"), saved.get(0).getAmount());
        assertEquals(new BigDecimal("52500.00"), saved.get(1).getAmount());
        assertEquals(new BigDecimal("105000.00"),
                saved.get(0).getAmount().add(saved.get(1).getAmount()));
        assertEquals("17:30", saved.get(1).getDepartureSchedule());
        assertEquals("Morteros", saved.get(0).getPickupLocality());
        assertEquals("Córdoba", saved.get(0).getDestination());
        assertEquals("IDA", saved.get(0).getRouteDirection());
        assertTrue(saved.get(0).getReservationCode().endsWith("-IDA"));
        assertEquals("Córdoba", saved.get(1).getPickupLocality());
        assertEquals("Morteros", saved.get(1).getDestination());
        assertEquals("VUELTA", saved.get(1).getRouteDirection());
        assertTrue(saved.get(1).getReservationCode().endsWith("-VUELTA"));
        saved.forEach(leg -> {
            assertSame(reservation.getPassenger(), leg.getPassenger());
            assertEquals(true, leg.getRequiresInvoice());
            assertEquals(true, leg.getPaymentVerified());
        });
    }

    @Test
    void roundTripStartingInCordobaAlignsCodesAndDirectionsWithAgenda() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        when(reservations.countSequenceByRouteAndDate(
                "Córdoba", "Miramar", LocalDate.of(2026, 8, 10))).thenReturn(0L);
        when(reservations.existsByReservationCode(any())).thenReturn(false);
        when(reservations.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        Reservation reservation = Reservation.builder()
                .passenger(Passenger.builder().currentBalance(BigDecimal.ZERO).build())
                .pickupLocality("Córdoba").destination("Miramar")
                .travelDate(LocalDate.of(2026, 8, 10))
                .returnDate(LocalDate.of(2026, 8, 12))
                .departureSchedule("14:00").roundTrip(true)
                .tripType(TripType.ROUND_TRIP).amount(new BigDecimal("1000.00"))
                .discountAmount(BigDecimal.ZERO).paymentVerified(false).build();

        List<Reservation> saved = service.saveReservationFlow(reservation, "03:00 AM");

        assertEquals("VUELTA", saved.get(0).getRouteDirection());
        assertTrue(saved.get(0).getReservationCode().endsWith("-VUELTA"));
        assertEquals("Córdoba", saved.get(0).getPickupLocality());
        assertEquals("Miramar", saved.get(0).getDestination());
        assertEquals("IDA", saved.get(1).getRouteDirection());
        assertTrue(saved.get(1).getReservationCode().endsWith("-IDA"));
        assertEquals("Miramar", saved.get(1).getPickupLocality());
        assertEquals("Córdoba", saved.get(1).getDestination());
    }

    @Test
    void generatesRouteBasedCodeWithThreeDigitSequence() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        when(reservations.countSequenceByRouteAndDate("Balnearia", "Córdoba", LocalDate.of(2026, 8, 1)))
                .thenReturn(0L);
        when(reservations.existsByReservationCode(any())).thenReturn(false);
        when(reservations.save(any(Reservation.class))).thenAnswer(invocation -> invocation.getArgument(0));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        Reservation reservation = reservation("Balnearia", "Córdoba");

        service.saveReservationFlow(reservation);

        assertEquals("BAL-COR-001", reservation.getReservationCode());
    }

    @Test
    void incrementsSequenceAndFallsBackToLunForMissingLocality() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        when(reservations.countSequenceByRouteAndDate("", "Morteros", LocalDate.of(2026, 8, 1)))
                .thenReturn(1L);
        when(reservations.existsByReservationCode(any())).thenReturn(false);
        when(reservations.save(any(Reservation.class))).thenAnswer(invocation -> invocation.getArgument(0));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        Reservation reservation = reservation(null, "Morteros");

        service.saveReservationFlow(reservation);

        assertEquals("LUN-MOR-002", reservation.getReservationCode());
    }

    @Test
    void fallsBackToLunForBlankDestination() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        when(reservations.countSequenceByRouteAndDate("Ansenuza", "", LocalDate.of(2026, 8, 1)))
                .thenReturn(0L);
        when(reservations.existsByReservationCode(any())).thenReturn(false);
        when(reservations.save(any(Reservation.class))).thenAnswer(invocation -> invocation.getArgument(0));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        Reservation reservation = reservation("Ansenuza", "   ");

        service.saveReservationFlow(reservation);

        assertEquals("ANS-LUN-001", reservation.getReservationCode());
    }

    private Reservation reservation(String origin, String destination) {
        return Reservation.builder()
                .passenger(Passenger.builder().currentBalance(BigDecimal.ZERO).build())
                .pickupLocality(origin)
                .destination(destination)
                .travelDate(LocalDate.of(2026, 8, 1))
                .amount(new BigDecimal("1000.00"))
                .discountAmount(BigDecimal.ZERO)
                .roundTrip(false)
                .paymentVerified(false)
                .build();
    }

    @Test
    void splitsFullNameWhenPassengerHasNoLastName() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(
                reservations,
                mock(ReservationEventRepository.class),
                passengers,
                mock(OnboardPassengerUseCase.class));
        Passenger passenger = Passenger.builder()
                .firstName("Juna Fenogloi")
                .lastName("Sin apellido")
                .currentBalance(BigDecimal.ZERO)
                .build();
        Reservation reservation = Reservation.builder()
                .passenger(passenger)
                .pickupLocality("Miramar")
                .destination("Cordoba")
                .travelDate(LocalDate.of(2026, 8, 1))
                .amount(new BigDecimal("1000.00"))
                .discountAmount(BigDecimal.ZERO)
                .roundTrip(false)
                .paymentVerified(false)
                .build();
        when(reservations.save(reservation)).thenReturn(reservation);

        service.saveReservationFlow(reservation);

        assertEquals("Juna", passenger.getFirstName());
        assertEquals("Fenogloi", passenger.getLastName());
        verify(passengers).save(passenger);
    }

    @Test
    void cancellationCreditsPaidReservationAmountAndUpdatesBothStatuses() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(
                reservations,
                mock(ReservationEventRepository.class),
                passengers,
                mock(OnboardPassengerUseCase.class));
        UUID reservationId = UUID.randomUUID();
        Passenger passenger = Passenger.builder()
                .currentBalance(new BigDecimal("100.00"))
                .build();
        Reservation reservation = Reservation.builder()
                .id(reservationId)
                .passenger(passenger)
                .amount(new BigDecimal("2500.00"))
                .paymentVerified(true)
                .status("CONFIRMED")
                .reservationCode("COR-MIR-001-VUELTA")
                .build();
        when(reservations.findByIdForUpdate(reservationId)).thenReturn(Optional.of(reservation));

        ReservationService.CancellationResult result =
                service.cancelReservation(reservationId, "PASSENGER");

        assertEquals(new BigDecimal("2600.00"), passenger.getCurrentBalance());
        assertEquals(new BigDecimal("2500.00"), result.creditedAmount());
        assertTrue(result.paymentVerified());
        assertEquals("CANCELLED", reservation.getStatus());
        assertEquals(Reservation.TravelStatus.CANCELED, reservation.getTravelStatus());
        verify(passengers).saveAndFlush(passenger);
    }

    @Test
    void cancellationRestoresBalanceUsedEvenWhenTransferWasNotVerified() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class), passengers,
                mock(OnboardPassengerUseCase.class));
        UUID reservationId = UUID.randomUUID();
        Passenger passenger = Passenger.builder().currentBalance(BigDecimal.ZERO).build();
        Reservation reservation = Reservation.builder()
                .id(reservationId)
                .passenger(passenger)
                .amount(new BigDecimal("1500.00"))
                .usedBalance(new BigDecimal("1000.00"))
                .paymentVerified(false)
                .status("PENDING_PAYMENT")
                .reservationCode("COR-MIR-099")
                .build();
        when(reservations.findByIdForUpdate(reservationId)).thenReturn(Optional.of(reservation));

        ReservationService.CancellationResult result =
                service.cancelReservation(reservationId, "PASSENGER");

        assertEquals(new BigDecimal("1000.00"), passenger.getCurrentBalance());
        assertEquals(new BigDecimal("1000.00"), result.creditedAmount());
        verify(passengers).saveAndFlush(passenger);
    }

    @Test
    void cancellationRestoresFullyUsedBalanceWhenCashAmountIsZero() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class), passengers,
                mock(OnboardPassengerUseCase.class));
        UUID reservationId = UUID.randomUUID();
        Passenger passenger = Passenger.builder().currentBalance(BigDecimal.ZERO).build();
        Reservation reservation = Reservation.builder()
                .id(reservationId).passenger(passenger).amount(BigDecimal.ZERO)
                .usedBalance(new BigDecimal("2500.00")).paymentVerified(true)
                .status("CONFIRMED").reservationCode("COR-MIR-100").build();
        when(reservations.findByIdForUpdate(reservationId)).thenReturn(Optional.of(reservation));

        ReservationService.CancellationResult result =
                service.cancelReservation(reservationId, "PASSENGER");

        assertEquals(new BigDecimal("2500.00"), result.creditedAmount());
        assertEquals(new BigDecimal("2500.00"), passenger.getCurrentBalance());
    }

    @Test
    void cancellationWithoutVerifiedPaymentDoesNotCreditBalanceAndAuditsReason() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationEventRepository events = mock(ReservationEventRepository.class);
        ReservationService service = new ReservationService(
                reservations, events, passengers, mock(OnboardPassengerUseCase.class));
        UUID reservationId = UUID.randomUUID();
        Passenger passenger = Passenger.builder()
                .currentBalance(new BigDecimal("100.00"))
                .build();
        Reservation reservation = Reservation.builder()
                .id(reservationId)
                .passenger(passenger)
                .amount(new BigDecimal("2500.00"))
                .paymentVerified(false)
                .paymentReceiptUrl("https://example.test/unverified-receipt.jpg")
                .status("PAYMENT_RECEIVED")
                .reservationCode("COR-MIR-002-VUELTA")
                .build();
        when(reservations.findByIdForUpdate(reservationId)).thenReturn(Optional.of(reservation));

        ReservationService.CancellationResult result =
                service.cancelReservation(reservationId, "PASSENGER");

        assertEquals(new BigDecimal("100.00"), passenger.getCurrentBalance());
        assertEquals(BigDecimal.ZERO, result.creditedAmount());
        assertTrue(!result.paymentVerified());
        assertEquals("CANCELLED", reservation.getStatus());
        assertEquals(Reservation.TravelStatus.CANCELED, reservation.getTravelStatus());
        verify(passengers, never()).saveAndFlush(passenger);
        ArgumentCaptor<ReservationEvent> eventCaptor =
                ArgumentCaptor.forClass(ReservationEvent.class);
        verify(events).save(eventCaptor.capture());
        assertEquals("CANCELLED_WITHOUT_REFUND_UNVERIFIED_PAYMENT",
                eventCaptor.getValue().getEventType());
    }

    @Test
    void rejectsCancellationWhenRouteWasSent() {
        assertCancellationLockedFor(Reservation.TravelStatus.ROUTE_SENT);
    }

    @Test
    void cancellingParentCancelsSplitReturnsAndCreditsOnlyTheirLegAmounts() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(
                reservations,
                mock(ReservationEventRepository.class),
                passengers,
                mock(OnboardPassengerUseCase.class));
        Passenger passenger = Passenger.builder().currentBalance(BigDecimal.ZERO).build();
        String groupCode = "ARR-COR-001";
        Reservation outbound = paidLeg(passenger, "ARR-COR-001-IDA", groupCode);
        Reservation returnLeg = paidLeg(passenger, "ARR-COR-001-VUELTA", groupCode);
        Reservation splitReturn = paidLeg(passenger, "VTA-BLK-f4ad-030", groupCode);
        when(reservations.findByIdForUpdate(outbound.getId())).thenReturn(Optional.of(outbound));
        when(reservations.findReservationGroupForUpdate(groupCode))
                .thenReturn(List.of(outbound, returnLeg, splitReturn));

        service.cancelReservation(outbound.getId(), "BOT_WHATSAPP");

        assertEquals("CANCELLED", outbound.getStatus());
        assertEquals("CANCELLED", returnLeg.getStatus());
        assertEquals("CANCELLED", splitReturn.getStatus());
        assertEquals(new BigDecimal("417000.00"), passenger.getCurrentBalance());
    }

    @Test
    void cancellingReturnLegAlsoCancelsOutboundLegFromBookingGroup() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class), passengers,
                mock(OnboardPassengerUseCase.class));
        Passenger passenger = Passenger.builder().currentBalance(BigDecimal.ZERO).build();
        String groupCode = "MIR-COR-021";
        Reservation outbound = paidLeg(passenger, groupCode + "-IDA", groupCode);
        Reservation returnLeg = paidLeg(passenger, groupCode + "-VUELTA", groupCode);
        when(reservations.findByIdForUpdate(returnLeg.getId())).thenReturn(Optional.of(returnLeg));
        when(reservations.findReservationGroupForUpdate(groupCode))
                .thenReturn(List.of(outbound, returnLeg));

        service.cancelReservation(returnLeg.getId(), "ADMIN_PANEL");

        assertEquals("CANCELLED", returnLeg.getStatus());
        assertEquals(Reservation.TravelStatus.CANCELED, returnLeg.getTravelStatus());
        assertEquals("CANCELLED", outbound.getStatus());
        assertEquals(Reservation.TravelStatus.CANCELED, outbound.getTravelStatus());
        assertEquals(new BigDecimal("278000.00"), passenger.getCurrentBalance());
        verify(reservations).saveAndFlush(returnLeg);
        verify(reservations).saveAndFlush(outbound);
    }

    @Test
    void creditsLegacyGroupBaseOnlyOnceIncludingEachLegExtraAndUsedBalance() {
        var reservations = mock(ReservationRepository.class);
        var passengers = mock(PassengerRepository.class);
        var service = new ReservationService(reservations, mock(ReservationEventRepository.class),
                passengers, mock(OnboardPassengerUseCase.class));
        var passenger = Passenger.builder().currentBalance(new BigDecimal("50.00")).build();
        var outbound = paidLeg(passenger, "LEGACY-IDA", "LEGACY");
        var back = paidLeg(passenger, "LEGACY-VUELTA", "LEGACY");
        outbound.setAmountIsGroupTotal(true);
        back.setAmountIsGroupTotal(true);
        outbound.setExtraAmount(new BigDecimal("100.00"));
        back.setExtraAmount(new BigDecimal("200.00"));
        outbound.setUsedBalance(new BigDecimal("300.00"));
        back.setUsedBalance(new BigDecimal("400.00"));
        when(reservations.findByIdForUpdate(back.getId())).thenReturn(Optional.of(back));
        when(reservations.findReservationGroupForUpdate("LEGACY")).thenReturn(List.of(outbound, back));

        assertEquals(new BigDecimal("140000.00"), service.cancelReservation(back.getId(), "PASSENGER").creditedAmount());
        assertEquals(new BigDecimal("140050.00"), passenger.getCurrentBalance());
        assertEquals("CANCELLED", outbound.getStatus());
        assertEquals("CANCELLED", back.getStatus());
        assertEquals(BigDecimal.ZERO, service.cancelReservation(back.getId(), "PASSENGER").creditedAmount());
        verify(passengers).saveAndFlush(passenger);
    }

    @Test
    void usesApprovedContributionForEachLegWhenPricesArePerLeg() {
        var reservations = mock(ReservationRepository.class);
        var service = new ReservationService(reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        var passenger = Passenger.builder().build();
        var outbound = paidLeg(passenger, "SPLIT-IDA", "SPLIT");
        var back = paidLeg(passenger, "SPLIT-VUELTA", "SPLIT");
        outbound.setApprovedPaymentAmount(new BigDecimal("50000.50"));
        back.setApprovedPaymentAmount(BigDecimal.ZERO);
        when(reservations.findByIdForUpdate(outbound.getId())).thenReturn(Optional.of(outbound));
        when(reservations.findReservationGroupForUpdate("SPLIT")).thenReturn(List.of(outbound, back));

        assertEquals(new BigDecimal("50000.50"), service.cancelReservation(outbound.getId(), "PASSENGER").creditedAmount());
    }

    @Test
    void creditsUnusedReturnSeatsFromGroupApprovalAfterOutboundWasConsumed() {
        var reservations = mock(ReservationRepository.class);
        var pricing = mock(PricingAndScheduleService.class);
        var service = new ReservationService(reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class), null, pricing);
        var passenger = Passenger.builder().build();
        var outbound = paidLeg(passenger, "GROUP-IDA", "GROUP");
        var back = paidLeg(passenger, "GROUP-VUELTA", "GROUP");
        outbound.setAmountIsGroupTotal(true);
        back.setAmountIsGroupTotal(true);
        outbound.setApprovedPaymentAmount(new BigDecimal("120000.00"));
        outbound.setTravelDate(com.lunaris.ansenuza.shared.ArgentinaTime.today().minusDays(1));
        outbound.setPassengerCount(3);
        back.setApprovedPaymentAmount(new BigDecimal("3000.00"));
        back.setPassengerCount(3);
        back.setReturnedPassengerCount(1);
        when(pricing.calculateOneWaySurcharge(3)).thenReturn(new BigDecimal("1000.00"));
        when(reservations.findByIdForUpdate(back.getId())).thenReturn(Optional.of(back));
        when(reservations.findReservationGroupForUpdate("GROUP")).thenReturn(List.of(outbound, back));

        assertEquals(new BigDecimal("41000.00"), service.cancelReservation(back.getId(), "PASSENGER").creditedAmount());
        assertEquals("CONFIRMED", outbound.getStatus());
        assertEquals(new BigDecimal("41000.00"), passenger.getCurrentBalance());
    }

    @Test
    void successiveSeatAndGroupCancellationsNeverCreditMoreThanGroupApproval() {
        var reservations = mock(ReservationRepository.class);
        var service = new ReservationService(reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        var passenger = Passenger.builder().build();
        var outbound = paidLeg(passenger, "SEATS-IDA", "SEATS");
        var back = paidLeg(passenger, "SEATS-VUELTA", "SEATS");
        outbound.setAmountIsGroupTotal(true);
        back.setAmountIsGroupTotal(true);
        outbound.setApprovedPaymentAmount(new BigDecimal("120001.01"));
        back.setApprovedPaymentAmount(BigDecimal.ZERO);
        back.setPassengerCount(3);
        when(reservations.findByIdForUpdate(back.getId())).thenReturn(Optional.of(back));
        when(reservations.findReservationGroupForUpdate("SEATS")).thenReturn(List.of(outbound, back));

        service.cancelOneUnusedReturnSeat(back.getId(), "ADMIN_PANEL");
        assertEquals(new BigDecimal("20000.17"), passenger.getCurrentBalance());
        assertEquals(new BigDecimal("40000.33"), back.getApprovedPaymentAmount());
        assertEquals(false, back.isAmountIsGroupTotal());

        service.cancelReservation(back.getId(), "ADMIN_PANEL");

        assertEquals(new BigDecimal("120001.01"), passenger.getCurrentBalance());
    }

    private Reservation paidLeg(Passenger passenger, String code, String groupCode) {
        return Reservation.builder()
                .id(UUID.randomUUID())
                .passenger(passenger)
                .reservationCode(code)
                .bookingGroupCode(groupCode)
                .amount(new BigDecimal("139000.00"))
                .paymentVerified(true)
                .status("CONFIRMED")
                .travelStatus(Reservation.TravelStatus.PENDING)
                .build();
    }

    @Test
    void rejectsCancellationWhenPassengerIsOnboard() {
        assertCancellationLockedFor(Reservation.TravelStatus.ONBOARD);
    }

    private void assertCancellationLockedFor(Reservation.TravelStatus travelStatus) {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(
                reservations,
                mock(ReservationEventRepository.class),
                passengers,
                mock(OnboardPassengerUseCase.class));
        UUID reservationId = UUID.randomUUID();
        Reservation reservation = Reservation.builder()
                .id(reservationId)
                .passenger(Passenger.builder().currentBalance(BigDecimal.ZERO).build())
                .status("CONFIRMED")
                .travelStatus(travelStatus)
                .amount(new BigDecimal("2500.00"))
                .build();
        when(reservations.findByIdForUpdate(reservationId)).thenReturn(Optional.of(reservation));

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> service.cancelReservation(reservationId, "PASSENGER"));

        assertEquals(
                "No se puede cancelar la reserva porque la ruta ya fue enviada al chofer o el viaje está en curso.",
                exception.getMessage());
        verify(reservations, never()).saveAndFlush(reservation);
        verify(passengers, never()).saveAndFlush(any());
    }

    @Test
    void pastOutboundCancellationKeepsOutboundAndCreditsOnlyUnusedReturn() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(reservations,
                mock(ReservationEventRepository.class), passengers,
                mock(OnboardPassengerUseCase.class));
        UUID outboundId = UUID.randomUUID();
        Passenger passenger = Passenger.builder().currentBalance(BigDecimal.ZERO).build();
        Reservation outbound = Reservation.builder()
                .id(outboundId).passenger(passenger).amount(new BigDecimal("5000.00"))
                .paymentVerified(true).status("CONFIRMED")
                .travelDate(LocalDate.now().minusDays(1))
                .reservationCode("SAN-COR-014-IDA").build();
        Reservation returnLeg = Reservation.builder()
                .id(UUID.randomUUID()).passenger(passenger).amount(new BigDecimal("5000.00"))
                .passengerCount(2).returnedPassengerCount(0)
                .paymentVerified(true).status("CONFIRMED")
                .reservationCode("SAN-COR-014-VUELTA").build();
        when(reservations.findByIdForUpdate(outboundId)).thenReturn(Optional.of(outbound));
        when(reservations.findReservationGroupForUpdate("SAN-COR-014"))
                .thenReturn(List.of(outbound, returnLeg));

        service.cancelReservation(outboundId, "PASSENGER");

        assertEquals("CONFIRMED", outbound.getStatus());
        assertEquals("CANCELLED", returnLeg.getStatus());
        assertEquals(new BigDecimal("5000.00"), passenger.getCurrentBalance());
    }

    @Test
    void cancellingReturnAfterConsumedOutboundDeductsOneWayRepricing() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        PricingAndScheduleService pricing = mock(PricingAndScheduleService.class);
        ReservationEventRepository events = mock(ReservationEventRepository.class);
        ReservationService service = new ReservationService(reservations, events, passengers,
                mock(OnboardPassengerUseCase.class), null, pricing);
        UUID outboundId = UUID.randomUUID();
        Passenger passenger = Passenger.builder().currentBalance(BigDecimal.ZERO).build();
        Reservation outbound = Reservation.builder().id(outboundId).passenger(passenger)
                .amount(new BigDecimal("50000.00")).extraAmount(BigDecimal.ZERO)
                .passengerCount(2).paymentVerified(true).status("CONFIRMED")
                .travelDate(LocalDate.now().minusDays(1))
                .reservationCode("SAN-COR-099-IDA").build();
        Reservation returnLeg = Reservation.builder().id(UUID.randomUUID()).passenger(passenger)
                .amount(new BigDecimal("50000.00")).passengerCount(2)
                .paymentVerified(true).status("CONFIRMED")
                .reservationCode("SAN-COR-099-VUELTA").build();
        when(reservations.findByIdForUpdate(outboundId)).thenReturn(Optional.of(outbound));
        when(reservations.findReservationGroupForUpdate("SAN-COR-099"))
                .thenReturn(List.of(outbound, returnLeg));
        when(pricing.calculateOneWaySurcharge(2)).thenReturn(new BigDecimal("16000.00"));

        ReservationService.CancellationResult result =
                service.cancelReservation(outboundId, "PASSENGER");

        assertEquals(new BigDecimal("34000.00"), result.creditedAmount());
        assertEquals(new BigDecimal("34000.00"), passenger.getCurrentBalance());
        assertEquals(new BigDecimal("16000.00"), outbound.getExtraAmount());
        assertEquals("CONFIRMED", outbound.getStatus());
        assertEquals("CANCELLED", returnLeg.getStatus());
        verify(events).save(org.mockito.ArgumentMatchers.argThat(event ->
                "ONE_WAY_REPRICED_AFTER_RETURN_CANCELLATION".equals(event.getEventType())));
    }

    @Test
    void partialReturnCancellationCreditsOnlyRemainingUnusedSeats() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        PassengerRepository passengers = mock(PassengerRepository.class);
        ReservationService service = new ReservationService(reservations,
                mock(ReservationEventRepository.class), passengers,
                mock(OnboardPassengerUseCase.class));
        UUID id = UUID.randomUUID();
        Passenger passenger = Passenger.builder().currentBalance(BigDecimal.ZERO).build();
        Reservation returnLeg = Reservation.builder()
                .id(id).passenger(passenger).amount(new BigDecimal("3000.00"))
                .passengerCount(3).returnedPassengerCount(1)
                .paymentVerified(true).status("PARTIALLY_COMPLETED")
                .travelStatus(Reservation.TravelStatus.PARTIALLY_COMPLETED)
                .reservationCode("SAN-COR-015-VUELTA").build();
        when(reservations.findByIdForUpdate(id)).thenReturn(Optional.of(returnLeg));

        service.cancelReservation(id, "PASSENGER");

        assertEquals(new BigDecimal("2000.00"), passenger.getCurrentBalance());
        assertEquals("CANCELLED", returnLeg.getStatus());
    }

    @Test
    void completedReservationCannotBeCancelled() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        ReservationService service = new ReservationService(reservations,
                mock(ReservationEventRepository.class), mock(PassengerRepository.class),
                mock(OnboardPassengerUseCase.class));
        UUID id = UUID.randomUUID();
        Reservation completed = Reservation.builder().id(id).status("COMPLETED")
                .travelStatus(Reservation.TravelStatus.COMPLETED)
                .reservationCode("SAN-COR-016-VUELTA").build();
        when(reservations.findByIdForUpdate(id)).thenReturn(Optional.of(completed));

        assertThrows(ReservationAlreadyCompletedException.class,
                () -> service.cancelReservation(id, "ADMIN_PANEL"));
    }

    @Test
    void genericUpdateDelegatesOnboardTransitionToCanonicalUseCase() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        ReservationEventRepository events = mock(ReservationEventRepository.class);
        OnboardPassengerUseCase onboardPassenger = mock(OnboardPassengerUseCase.class);
        ReservationService service = new ReservationService(
                reservations,
                events,
                mock(PassengerRepository.class),
                onboardPassenger);
        UUID reservationId = UUID.randomUUID();
        Driver driver = new Driver();
        driver.setId(UUID.randomUUID());
        Reservation existing = Reservation.builder()
                .id(reservationId)
                .passenger(Passenger.builder().phone("5493511111111").build())
                .driver(driver)
                .travelDate(LocalDate.of(2026, 8, 1))
                .travelStatus(Reservation.TravelStatus.PENDING)
                .build();
        Reservation update = new Reservation();
        update.setTravelStatus(Reservation.TravelStatus.ONBOARD);
        when(reservations.findById(reservationId)).thenReturn(Optional.of(existing));
        when(reservations.saveAndFlush(existing)).thenReturn(existing);
        when(onboardPassenger.updateTravelStatus(
                reservationId, Reservation.TravelStatus.ONBOARD))
                .thenReturn(existing);

        Reservation result = service.updateReservation(
                reservationId, update, "ADMIN_PANEL");

        assertSame(existing, result);
        verify(onboardPassenger).updateTravelStatus(
                reservationId, Reservation.TravelStatus.ONBOARD);
    }

    @Test
    void openReturnCreatesUndatedReturnAndCopiesReceipt() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        when(reservations.countSequenceByRouteAndDate(any(), any(), any())).thenReturn(0L);
        when(reservations.existsByReservationCode(any())).thenReturn(false);
        when(reservations.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));
        Reservation outbound = reservation("Morteros", "Córdoba");
        outbound.setRoundTrip(true);
        outbound.setTripType(TripType.OPEN_RETURN);
        outbound.setAmount(new BigDecimal("2000.00"));
        outbound.setPaymentReceiptUrl("https://receipts.example/payment.jpg");

        var saved = service.saveReservationFlow(outbound);

        assertEquals(2, saved.size());
        Reservation openReturn = saved.get(1);
        assertNull(openReturn.getTravelDate());
        assertEquals(Reservation.TravelStatus.OPEN_RETURN, openReturn.getTravelStatus());
        assertEquals(new BigDecimal("1000.00"), openReturn.getAmount());
        assertEquals(outbound.getPaymentReceiptUrl(), openReturn.getPaymentReceiptUrl());
    }

    @Test
    void flexibleReturnRequiresEstimateOrPreference() {
        Reservation input = reservation("Morteros", "Córdoba");
        input.setRoundTrip(true);
        input.setTripType(TripType.OPEN_RETURN);
        input.setFlexibleReturnTime(true);
        org.junit.jupiter.api.Assertions.assertThrows(
                com.lunaris.ansenuza.domain.exception.DomainValidationException.class,
                input::validateFlexibleReturn);
        input.setReturnTimePreference("Por la tarde");
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(input::validateFlexibleReturn);
        input.setTripType(TripType.ONE_WAY);
        org.junit.jupiter.api.Assertions.assertThrows(
                com.lunaris.ansenuza.domain.exception.DomainValidationException.class,
                input::validateFlexibleReturn);
    }

    @Test
    void flexibleReturnPreservesEstimateWithoutSchedulingSeats() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        when(reservations.countSequenceByRouteAndDate(any(), any(), any())).thenReturn(0L);
        when(reservations.existsByReservationCode(any())).thenReturn(false);
        when(reservations.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        var capacityLocks = mock(com.lunaris.ansenuza.domain.repository.CapacityLockRepository.class);
        when(capacityLocks.findForUpdate(any())).thenReturn(new com.lunaris.ansenuza.domain.model.CapacityLock("test"));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class), capacityLocks);
        Reservation outbound = reservation("Morteros", "Córdoba");
        outbound.setRoundTrip(true);
        outbound.setTripType(TripType.OPEN_RETURN);
        outbound.setFlexibleReturnTime(true);
        outbound.setDepartureSchedule("03:00 AM");
        outbound.setReturnDate(LocalDate.of(2027, 1, 20));
        outbound.setTravelDate(LocalDate.of(2027, 1, 10));
        outbound.setReturnTimePreference("  Después del mediodía  ");
        outbound.setAmount(new BigDecimal("2000.00"));
        outbound.setPaymentReceiptUrl("https://receipts.example/payment.jpg");

        var saved = service.saveReservationFlow(outbound);

        org.mockito.Mockito.verify(capacityLocks, org.mockito.Mockito.times(1)).ensureExists(any());
        org.mockito.Mockito.verify(reservations, org.mockito.Mockito.times(1))
                .countReservedSeats(outbound.getTravelDate(), outbound.getDepartureSchedule());
        assertEquals(2, saved.size());
        Reservation openReturn = saved.get(1);
        assertNull(openReturn.getTravelDate());
        assertNull(openReturn.getDepartureSchedule());
        assertTrue(openReturn.isFlexibleReturnTime());
        assertEquals(LocalDate.of(2027, 1, 20), openReturn.getReturnDate());
        assertEquals("Después del mediodía", openReturn.getReturnTimePreference());
        assertEquals(Reservation.TravelStatus.OPEN_RETURN, openReturn.getTravelStatus());
        assertEquals(new BigDecimal("1000.00"), openReturn.getAmount());
        assertEquals(outbound.getPaymentReceiptUrl(), openReturn.getPaymentReceiptUrl());
    }

    @Test
    void assigningDateToOpenReturnMovesItToPending() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        ReservationEventRepository events = mock(ReservationEventRepository.class);
        ReservationService service = new ReservationService(
                reservations, events, mock(PassengerRepository.class),
                mock(OnboardPassengerUseCase.class));
        UUID id = UUID.randomUUID();
        Reservation openReturn = Reservation.builder()
                .id(id).travelStatus(Reservation.TravelStatus.OPEN_RETURN)
                .reservationCode("MOR-COR-030-VUELTA").build();
        LocalDate scheduledDate = LocalDate.of(2026, 9, 15);
        Reservation update = Reservation.builder().travelDate(scheduledDate).build();
        when(reservations.findById(id)).thenReturn(Optional.of(openReturn));
        when(reservations.saveAndFlush(openReturn)).thenReturn(openReturn);

        Reservation saved = service.updateReservation(id, update, "ADMIN_PANEL");

        assertEquals(scheduledDate, saved.getTravelDate());
        assertEquals(Reservation.TravelStatus.PENDING, saved.getTravelStatus());
        verify(reservations).saveAndFlush(openReturn);
    }

    @Test
    void verifyPaymentLocksAndUpdatesManagedReservation() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        UUID id = UUID.randomUUID();
        Reservation reservation = Reservation.builder()
                .id(id).paymentVerified(false).status("PAYMENT_RECEIVED").build();
        when(reservations.findById(id)).thenReturn(Optional.of(reservation));
        when(reservations.findByIdForUpdate(id)).thenReturn(Optional.of(reservation));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));

        Reservation result = service.verifyPayment(id);

        assertSame(reservation, result);
        assertEquals(true, reservation.getPaymentVerified());
        assertEquals("CONFIRMED", reservation.getStatus());
        assertNotNull(reservation.getPaymentConfirmedAt());
        verify(reservations).findByIdForUpdate(id);
        verify(reservations).saveAllAndFlush(List.of(reservation));
    }

    @Test
    void verifyPaymentSynchronizesBothRoundTripLegs() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        UUID outboundId = UUID.randomUUID();
        Reservation outbound = Reservation.builder().id(outboundId)
                .reservationCode("ARR-COR-001-IDA").paymentVerified(false)
                .status("PAYMENT_RECEIVED").build();
        Reservation returned = Reservation.builder().id(UUID.randomUUID())
                .reservationCode("ARR-COR-001-VUELTA").paymentVerified(false)
                .status("PENDING_PAYMENT").build();
        when(reservations.findById(outboundId)).thenReturn(Optional.of(outbound));
        when(reservations.findReservationGroupForUpdate("ARR-COR-001"))
                .thenReturn(List.of(outbound, returned));
        ReservationService service = new ReservationService(
                reservations, mock(ReservationEventRepository.class),
                mock(PassengerRepository.class), mock(OnboardPassengerUseCase.class));

        service.verifyPayment(outboundId);

        assertTrue(outbound.getPaymentVerified());
        assertTrue(returned.getPaymentVerified());
        assertEquals("CONFIRMED", outbound.getStatus());
        assertEquals("CONFIRMED", returned.getStatus());
        assertNotNull(outbound.getPaymentConfirmedAt());
        assertEquals(outbound.getPaymentConfirmedAt(), returned.getPaymentConfirmedAt());
        verify(reservations).saveAllAndFlush(List.of(outbound, returned));
    }
}
