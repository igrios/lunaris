package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.application.port.InvoiceStoragePort;
import com.lunaris.ansenuza.domain.model.*;
import com.lunaris.ansenuza.domain.model.service.*;
import com.lunaris.ansenuza.domain.repository.*;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppMessagingAdapter;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.TestTransaction;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:manual-bookings;DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "lunaris.public-base-url=https://lunaris.test", "lunaris.manual-notification.retry-ms=3600000"
})
@Import({ChatInboxService.class, com.lunaris.ansenuza.infrastructure.chat.WebSocketLiveChatAdapter.class, CreateManualReservationUseCase.class, ReservationService.class, ManualReservationNotificationService.class,
        ManualReservationChatHandoffService.class,
        IssueInvoiceUseCase.class, InvoicePersistenceService.class,
        WhatsAppConversationWindowService.class, MarkTripAsPaidService.class})
class ManualReservationIntegrationTest {
    @Autowired ReservationService service;
    @Autowired CreateManualReservationUseCase manual;
    @Autowired ReservationRepository reservations;
    @Autowired PassengerRepository passengers;
    @Autowired InvoiceRepository invoices;
    @Autowired ChatMessageRepository chats;
    @Autowired ManualReservationNotificationService notifications;
    @Autowired IssueInvoiceUseCase invoicing;
    @Autowired ApplicationEventPublisher events;
    @Autowired MarkTripAsPaidService payments;
    @Autowired ReservationEventRepository audit;
    @Autowired ConversationSessionRepository sessions;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.lunaris.ansenuza.infrastructure.chat.WebSocketLiveChatAdapter liveChat;
    @MockitoBean org.springframework.messaging.simp.SimpMessagingTemplate socket;
    @Autowired ChatConversationRepository conversations;
    @MockitoBean WhatsAppMessagingAdapter messaging;
    @MockitoBean InvoiceStoragePort storage;
    @MockitoBean OnboardPassengerUseCase onboarding;
    @MockitoBean CapacityLockRepository capacity;
    @MockitoBean PricingAndScheduleService pricing;
    private static int nextPhone;

    @Test
    void mutedManualPassengerMessagesPersistAndBroadcastWithoutBotMenuEvenAfterHours() {
        var input = specialBooking();
        manual.execute(input, null);
        commit();
        var whatsApp = mock(com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppService.class);
        var operation = mock(OperationControlService.class);
        var promotion = mock(ProcessPromotionCommandUseCase.class);
        var cancellation = mock(ReservationCancellationService.class);
        var orchestrator = new com.lunaris.ansenuza.application.conversation.ConversationOrchestrator(
                List.of(), sessions, liveChat, operation, cancellation, mock(DriverRepository.class),
                reservations, whatsApp, promotion, onboarding);
        String phone = input.getPassenger().getPhone();
        for (String text : List.of("hola", "Retiro: Belgrano 450, Suardi", "Acompañantes: Ana y Juan")) {
            orchestrator.process(new com.lunaris.ansenuza.application.conversation.IncomingMessage(phone,
                    com.lunaris.ansenuza.application.conversation.IncomingMessage.MessageType.TEXT, text, null));
            assertThat(chats.findAll()).anyMatch(message -> phone.equals(message.getPhoneNumber())
                    && text.equals(message.getMessageText()) && !message.isFromOperator());
        }
        assertThat(conversations.findByPhoneNumber(phone).orElseThrow().getUnreadCount()).isEqualTo(3);
        verify(socket, times(3)).convertAndSend(eq("/topic/messages/" + phone), any(ChatMessage.class));
        verifyNoInteractions(whatsApp, promotion, cancellation, operation);
        assertThat(sessions.findByPhoneNumber(phone)).get().satisfies(s -> {
            assertThat(s.isBotPaused()).isTrue();
            assertThat(s.isManuallyPaused()).isTrue();
        });
    }

    @Test
    void manualCommitPausesChatAndPreservesExistingConversationAndHistory() {
        var input = specialBooking();
        var phone = input.getPassenger().getPhone();
        sessions.saveAndFlush(ConversationSession.builder().phoneNumber(phone).currentStep("ASK_ADDRESS")
                .assignedOperator("operador-test").build());
        chats.saveAndFlush(ChatMessage.builder().phoneNumber(phone).messageText("Historial previo")
                .fromOperator(false).timestamp(com.lunaris.ansenuza.shared.ArgentinaTime.now()).build());
        manual.execute(input, null);
        commit();
        var session = sessions.findByPhoneNumber(phone).orElseThrow();
        assertThat(session.isBotPaused()).isTrue();
        assertThat(session.isManuallyPaused()).isTrue();
        assertThat(session.getCurrentStep()).isEqualTo("ASK_ADDRESS");
        assertThat(session.getAssignedOperator()).isEqualTo("operador-test");
        assertThat(chats.findAll()).anyMatch(message -> "Historial previo".equals(message.getMessageText()));
        verify(liveChat).conversationChanged();
    }

    @Test
    void newManualChatIsPausedAndRollbackDoesNotCreatePausedSession() {
        var input = specialBooking();
        var phone = input.getPassenger().getPhone();
        manual.execute(input, null);
        TestTransaction.flagForRollback();
        TestTransaction.end();
        assertThat(sessions.findByPhoneNumber(phone)).isEmpty();
        verifyNoInteractions(liveChat, messaging);
    }

    @Test
    void mutedSpecialCanBeInvoicedWithoutSendingTripDetailsOrPdf() {
        var input = specialBooking();
        input.setSpecialWhatsappAllowed(false);
        input.setPaymentVerified(true);
        var saved = manual.execute(input, null).getFirst();
        commit();

        var invoice = invoicing.issue(saved.getId(), new byte[] {37, 80, 68, 70});
        assertThat(invoice.getSentViaWhatsapp()).isFalse();
        var stored = reservations.findById(saved.getId()).orElseThrow();
        assertThat(stored.isInvoiceIssued()).isTrue();
        assertThat(stored.getInvoiceUrl()).isNotBlank();
        verifyNoInteractions(messaging);
    }

    @Test
    void specialBookingUsesFreeRouteAndTotalPriceWithoutRegularCapacityOrFiscalDocument() {
        Reservation input = specialBooking();
        chats.saveAndFlush(ChatMessage.builder().phoneNumber(input.getPassenger().getPhone())
                .messageText("Hola").fromOperator(false)
                .timestamp(com.lunaris.ansenuza.shared.ArgentinaTime.now()).build());
        Reservation saved = manual.execute(input, null).getFirst();
        verifyNoInteractions(messaging);
        commit();
        assertThat(sessions.findByPhoneNumber(input.getPassenger().getPhone())).get()
                .satisfies(s -> { assertThat(s.isBotPaused()).isTrue(); assertThat(s.isManuallyPaused()).isTrue(); });
        Reservation stored = reservations.findById(saved.getId()).orElseThrow();
        assertThat(stored.getPickupLocality()).isEqualTo("De Suardi");
        assertThat(stored.getDestination()).isEqualTo("Alta Gracia");
        assertThat(stored.getAmount()).isEqualByComparingTo("480002.00");
        assertThat(stored.getCustomPrice()).isEqualByComparingTo("120000.50");
        assertThat(stored.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(stored.getPaymentVerified()).isFalse();
        assertThat(stored.isInvoiceIssued()).isFalse();
        assertThat(stored.getInvoiceUrl()).isNull();
        assertThat(stored.getPaymentExpiresAt()).isNull();
        assertThat(stored.getPassengerCount()).isEqualTo(4);
        assertThat(reservations.findSpecialAgendaTrips(stored.getTravelDate()))
                .extracting(Reservation::getId).contains(saved.getId());
        assertThat(reservations.countReservedSeats(stored.getTravelDate(), "08:00")).isZero();
        assertThat(reservations.findReturnCapacityCandidates(stored.getTravelDate()))
                .extracting(Reservation::getId).doesNotContain(saved.getId());
        assertThat(reservations.findActiveManifest(stored.getTravelDate(), "08:00", false))
                .extracting(Reservation::getId).doesNotContain(saved.getId());
        verifyNoInteractions(pricing, capacity, storage);
        assertThat(invoices.findByReservationId(saved.getId())).isEmpty();
        verify(messaging, never()).sendTemplate(anyString(), anyString(), anyList(), any());
        verify(messaging).sendText(anyString(), anyString(), any());
        events.publishEvent(new PassengerMessageReceived(input.getPassenger().getPhone()));
        verify(messaging).sendText(eq(input.getPassenger().getPhone()), contains("Pago: Pendiente"), any());
        verify(messaging, never()).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void specialAgreedGroupTotalIsPersistedWithoutMultiplyingPassengers() {
        Reservation input = specialBooking();
        input.setCustomPrice(new BigDecimal("83000.01"));
        input.setCustomPriceIsTotal(true);
        input.setPassengerCount(9);
        Reservation saved = manual.execute(input, null).getFirst();
        reservations.flush();
        Reservation stored = reservations.findById(saved.getId()).orElseThrow();
        assertThat(stored.getAmount()).isEqualByComparingTo("83000.01");
        assertThat(stored.isCustomPriceIsTotal()).isTrue();
        assertThat(stored.getTripCategory()).isEqualTo(TripCategory.SPECIAL);
        assertThat(stored.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(stored.getPickupLocality()).isEqualTo("De Suardi");
        assertThat(stored.getDestination()).isEqualTo("Alta Gracia");
        verifyNoInteractions(pricing, capacity, storage);
    }

    @Test
    void specialAgreedTotalIsDistributedAcrossRoundTripLegsOnce() {
        Reservation input = specialBooking();
        input.setCustomPrice(new BigDecimal("83000.01"));
        input.setCustomPriceIsTotal(true);
        input.setRoundTrip(true);
        input.setTripType(TripType.ROUND_TRIP);
        input.setReturnDate(input.getTravelDate().plusDays(2));
        var legs = manual.execute(input, "19:15");
        assertThat(legs).hasSize(2).allMatch(Reservation::isCustomPriceIsTotal);
        assertThat(BookingInvoiceAmount.total(legs)).isEqualByComparingTo("83000.01");
    }

    @Test
    void specialPassengerLimitAndPerPersonPriceAreEnforcedInDomain() {
        for (int count : new int[] {0, 10}) {
            Reservation invalid = specialBooking();
            invalid.setPassengerCount(count);
            assertThatThrownBy(() -> manual.execute(invalid, null))
                    .isInstanceOf(com.lunaris.ansenuza.domain.exception.DomainValidationException.class)
                    .hasMessageContaining("1 a 9");
        }
        Reservation solo = specialBooking();
        solo.setPassengerCount(1);
        solo.setCustomPrice(new BigDecimal("83000.01"));
        assertThat(manual.execute(solo, null).getFirst().getAmount()).isEqualByComparingTo("83000.01");
        Reservation group = specialBooking();
        group.setCustomPrice(new BigDecimal("83000.01"));
        group.setPassengerCount(9);
        assertThat(manual.execute(group, null).getFirst().getAmount()).isEqualByComparingTo("747000.09");
        verifyNoInteractions(messaging);
    }

    @Test
    void specialWithoutPickupAddressPersistsAndRequestsAddressAfterTemplateReply() {
        var bookings = new java.util.ArrayList<Reservation>();
        for (String address : new String[] {null, "", "   "}) {
            Reservation input = specialBooking();
            input.setPickupAddress(address);
            Reservation saved = manual.execute(input, null).getFirst();
            bookings.add(saved);
            assertThat(reservations.findById(saved.getId()).orElseThrow().getPickupAddress()).isEqualTo(address);
        }
        verifyNoInteractions(messaging);
        commit();
        verify(messaging, times(3)).sendTemplate(anyString(), eq("contacto_pasajero"), eq(List.of("Ana")), any());
        verify(messaging, never()).sendText(anyString(), anyString(), any());
        bookings.forEach(r -> events.publishEvent(new PassengerMessageReceived(r.getPassenger().getPhone())));
        verify(messaging, times(3)).sendText(anyString(), contains("Por favor, indicanos tu dirección exacta de retiro"), any());
        verify(messaging, never()).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void agendaPaymentAndInvoiceUsePassengerTotalForSingleAndRoundTrip() {
        var booking = specialBooking();
        booking.setCustomPrice(new BigDecimal("86000.00"));
        booking.setPassengerCount(3);
        var single = manual.execute(booking, null).getFirst();
        var returnBooking = specialBooking();
        returnBooking.setCustomPrice(new BigDecimal("86000.00"));
        returnBooking.setPassengerCount(3);
        returnBooking.setRoundTrip(true);
        returnBooking.setTripType(TripType.ROUND_TRIP);
        returnBooking.setReturnDate(returnBooking.getTravelDate().plusDays(1));
        var legs = manual.execute(returnBooking, "19:15");
        commit();
        assertThat(com.lunaris.ansenuza.infrastructure.web.dto.reservation.SpecialAgendaTripView.from(single).totalPrice())
                .isEqualByComparingTo("258000.00");
        assertThat(legs).allSatisfy(leg ->
                assertThat(com.lunaris.ansenuza.infrastructure.web.dto.reservation.SpecialAgendaTripView.from(leg).totalPrice())
                        .isEqualByComparingTo("129000.00"));
        payments.markTripAsPaid(single.getId(), "operador-test");
        payments.markTripAsPaid(legs.getLast().getId(), "operador-test");
        assertThat(invoicing.issue(single.getId(), new byte[] {37, 80, 68, 70}).getAmount()).isEqualByComparingTo("258000.00");
        assertThat(invoicing.issue(legs.getLast().getId(), new byte[] {37, 80, 68, 70}).getAmount()).isEqualByComparingTo("258000.00");
    }

    @Test
    void pendingSpecialCannotIssueOrPersistInvoiceAndPaymentIsIdempotent() {
        Reservation saved = manual.execute(specialBooking(), null).getFirst();
        commit();
        assertThatThrownBy(() -> invoicing.issue(saved.getId(), new byte[] {1}))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> invoicePersistence.persistUploadedInvoice(new InvoicePersistenceService.InvoiceData(
                saved.getId(), "F-SPECIAL", "Ana Pérez", "27123456789", saved.getCustomPrice(), "/test.pdf")))
                .isInstanceOf(com.lunaris.ansenuza.domain.exception.DomainValidationException.class);
        verifyNoInteractions(storage);
        Reservation paid = payments.markTripAsPaid(saved.getId(), "operador-test");
        var paidAt = paid.getPaymentConfirmedAt();
        assertThat(paid.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(paid.isInvoiceIssued()).isFalse();
        long auditCount = audit.count();
        assertThat(payments.markTripAsPaid(saved.getId(), "operador-test").getPaymentConfirmedAt()).isEqualTo(paidAt);
        assertThat(audit.count()).isEqualTo(auditCount);
        Invoice invoice = invoicing.issue(saved.getId(), new byte[] {37, 80, 68, 70});
        assertThat(invoice.getAmount()).isEqualByComparingTo("480002.00");
        assertThat(reservations.findById(saved.getId()).orElseThrow().isInvoiceIssued()).isTrue();
    }

    @Autowired InvoicePersistenceService invoicePersistence;

    @Test
    void specialRoundTripPaysBothLegsAndBillsAgreedTotalOnce() {
        Reservation input = specialBooking();
        input.setRoundTrip(true);
        input.setTripType(TripType.ROUND_TRIP);
        input.setReturnDate(input.getTravelDate().plusDays(2));
        var legs = manual.execute(input, "19:15");
        commit();
        assertThat(legs).hasSize(2);
        assertThat(BookingInvoiceAmount.total(legs)).isEqualByComparingTo("480002.00");
        assertThat(legs.getLast().getOriginCustom()).isEqualTo("Alta Gracia");
        assertThat(legs.getLast().getDestinationCustom()).isEqualTo("De Suardi");
        payments.markTripAsPaid(legs.getLast().getId(), "operador-test");
        var paid = reservations.findReservationGroup(legs.getFirst().getBookingGroupCode());
        assertThat(paid).allMatch(r -> r.getPaymentStatus() == PaymentStatus.PAID && !r.isInvoiceIssued());
        Invoice invoice = invoicing.issue(legs.getLast().getId(), new byte[] {37, 80, 68, 70});
        assertThat(invoice.getAmount()).isEqualByComparingTo("480002.00");
        assertThat(reservations.findReservationGroup(legs.getFirst().getBookingGroupCode()))
                .allMatch(Reservation::isInvoiceIssued);
        verifyNoInteractions(pricing, capacity);
    }

    @Test
    void invalidSpecialIsRejectedBeforeWritingPassengerOrSchedulingNotification() {
        Reservation input = specialBooking();
        input.setOriginCustom(" ");
        long count = passengers.count();
        assertThatThrownBy(() -> manual.execute(input, null))
                .isInstanceOf(com.lunaris.ansenuza.domain.exception.DomainValidationException.class);
        assertThat(passengers.count()).isEqualTo(count);
        verifyNoInteractions(messaging, storage, pricing, capacity);
    }

    @Test
    void specialCreationAcceptsOperatorValidatedPaymentAndIsVisibleForBilling() {
        Reservation input = specialBooking();
        input.setPaymentStatus(PaymentStatus.PAID);
        input.setRequiresInvoice(false);
        var saved = manual.execute(input, null).getFirst();
        assertThat(saved.getPaymentVerified()).isTrue();
        assertThat(saved.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(saved.getRequiresInvoice()).isTrue();
        assertThat(reservations.findPendingInvoiceReservations()).extracting(Reservation::getId).contains(saved.getId());
    }

    @Test
    void manualReceiptAutomaticallyMakesRegularBookingPaidAndVisibleWithoutInvoiceCheckbox() {
        var saved = manual.execute(booking(false), null).getFirst();
        assertThat(saved.getPaymentVerified()).isTrue();
        assertThat(saved.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(saved.getRequiresInvoice()).isTrue();
        assertThat(saved.getTripCategory()).isEqualTo(TripCategory.REGULAR);
        assertThat(reservations.findPendingInvoiceReservations()).extracting(Reservation::getId).contains(saved.getId());
    }

    @Test
    void editingRoundTripUpdatesSameIdsCodesAndTotalAndRepeatedSaveDoesNotNotifyAgain() {
        var input = specialBooking();
        input.setCustomPriceIsTotal(true);
        input.setRoundTrip(true);
        input.setTripType(TripType.ROUND_TRIP);
        input.setReturnDate(input.getTravelDate().plusDays(1));
        var legs = manual.execute(input, "18:00");
        var ids = legs.stream().map(Reservation::getId).toList();
        var codes = legs.stream().map(Reservation::getReservationCode).toList();
        long count = reservations.count();
        var edit = specialBooking();
        edit.setPassenger(input.getPassenger());
        edit.setId(legs.getFirst().getId());
        edit.setRoundTrip(true);
        edit.setTripType(TripType.ROUND_TRIP);
        edit.setReturnDate(edit.getTravelDate().plusDays(2));
        edit.setCustomPriceIsTotal(true);
        edit.setCustomPrice(new BigDecimal("83000.01"));
        edit.setPickupAddress("Dirección corregida");
        edit.setPaymentVerified(true);
        var updated = manual.execute(edit, "19:00");
        assertThat(reservations.count()).isEqualTo(count);
        assertThat(updated).extracting(Reservation::getId).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(updated).extracting(Reservation::getReservationCode).containsExactlyInAnyOrderElementsOf(codes);
        assertThat(updated).allMatch(r -> r.getPaymentVerified() && r.getRequiresInvoice() && r.getPaymentStatus() == PaymentStatus.PAID);
        assertThat(BookingInvoiceAmount.total(updated)).isEqualByComparingTo("83000.01");
        long auditCount = audit.count();
        manual.execute(edit, "19:00");
        assertThat(audit.count()).isEqualTo(auditCount);
        assertThat(reservations.count()).isEqualTo(count);
    }

    @Test
    void correctingInternalNotesKeepsThePreviousWhatsAppConfirmation() {
        var input = specialBooking();
        var saved = manual.execute(input, null).getFirst();
        var sentAt = com.lunaris.ansenuza.shared.ArgentinaTime.now().minusHours(1)
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        saved.setManualConfirmationSentAt(sentAt);
        saved.setManualNotificationPending(false);
        reservations.saveAndFlush(saved);

        var edit = saved.toBuilder().notes("Corrección de oficina").build();
        var updated = manual.execute(edit, null).getFirst();

        assertThat(updated.getNotes()).isEqualTo("Corrección de oficina");
        assertThat(updated.isManualNotificationPending()).isFalse();
        assertThat(updated.getManualConfirmationSentAt()).isEqualTo(sentAt);
    }

    @Test
    void explicitRegularSelectionUpdatesExistingSpecialWithoutDuplicatingOrKeepingFreeFields() {
        var original = manual.execute(specialBooking(), null).getFirst();
        long count = reservations.count();
        String code = original.getReservationCode();
        var edit = booking(false);
        edit.setId(original.getId());
        edit.setPassenger(original.getPassenger());
        edit.setOriginCustom("Dato libre anterior");
        var saved = manual.execute(edit, null).getFirst();
        assertThat(saved.getId()).isEqualTo(original.getId());
        assertThat(saved.getReservationCode()).isEqualTo(code);
        assertThat(saved.getTripCategory()).isEqualTo(TripCategory.REGULAR);
        assertThat(saved.getOriginCustom()).isNull();
        assertThat(saved.getCustomPrice()).isNull();
        assertThat(reservations.count()).isEqualTo(count);
    }

    @Test
    void activeWindowSendsOneConfirmationAndThenOnlyTheInvoiceEvenWhenRequestedTwice() {
        var input = specialBooking();
        input.setPaymentVerified(true);
        chats.saveAndFlush(ChatMessage.builder().phoneNumber(input.getPassenger().getPhone()).messageText("Hola")
                .fromOperator(false).timestamp(com.lunaris.ansenuza.shared.ArgentinaTime.now()).build());
        var saved = manual.execute(input, null).getFirst();
        commit();
        verify(messaging, never()).sendTemplate(anyString(), anyString(), anyList(), any());
        verify(messaging).sendText(eq(input.getPassenger().getPhone()), contains("Tu viaje"), any());
        invoicing.issue(saved.getId(), new byte[] {37,80,68,70});
        var url = reservations.findById(saved.getId()).orElseThrow().getInvoiceUrl();
        notifications.invoiceReady(saved.getId(), url);
        verify(messaging, times(1)).sendText(anyString(), anyString(), any());
        verify(messaging, times(1)).sendDocumentUrl(anyString(), eq(url), anyString(), anyString(), any());
    }

    @Test
    void invoiceReadyWhileConfirmationIsInFlightDoesNotDuplicateOrLoseDelivery() {
        var input = specialBooking();
        input.setPaymentVerified(true);
        chats.saveAndFlush(ChatMessage.builder().phoneNumber(input.getPassenger().getPhone()).messageText("Hola")
                .fromOperator(false).timestamp(com.lunaris.ansenuza.shared.ArgentinaTime.now()).build());
        var accepted = new java.util.concurrent.atomic.AtomicReference<Consumer<Boolean>>();
        doAnswer(call -> { accepted.set(call.getArgument(2)); return null; })
                .when(messaging).sendText(anyString(), anyString(), any());
        var saved = manual.execute(input, null).getFirst();
        commit();
        var invoice = invoicing.issue(saved.getId(), new byte[] {37,80,68,70});
        verify(messaging, never()).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        accepted.get().accept(true);
        verify(messaging, times(1)).sendText(anyString(), anyString(), any());
        verify(messaging, times(1)).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        assertThat(invoices.findById(invoice.getId()).orElseThrow().getSentViaWhatsapp()).isTrue();
    }

    @Test
    void failedInvoiceDeliveryRetriesOnlyPdfAfterConfirmationWasAccepted() {
        var input = specialBooking();
        input.setPaymentVerified(true);
        chats.saveAndFlush(ChatMessage.builder().phoneNumber(input.getPassenger().getPhone()).messageText("Hola")
                .fromOperator(false).timestamp(com.lunaris.ansenuza.shared.ArgentinaTime.now()).build());
        var saved = manual.execute(input, null).getFirst();
        commit();
        doAnswer(call -> { call.<Consumer<Boolean>>getArgument(4).accept(false); return null; })
                .when(messaging).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        var invoice = invoicing.issue(saved.getId(), new byte[] {37,80,68,70});
        assertThat(reservations.findById(saved.getId()).orElseThrow().isManualNotificationPending()).isTrue();
        doAnswer(call -> { call.<Consumer<Boolean>>getArgument(4).accept(true); return null; })
                .when(messaging).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        notifications.deliver(saved.getId(), false);
        verify(messaging, times(1)).sendText(anyString(), anyString(), any());
        verify(messaging, times(2)).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        assertThat(invoices.findById(invoice.getId()).orElseThrow().getSentViaWhatsapp()).isTrue();
    }

    @Test
    void cancelledSpecialTripCannotBePaid() {
        Reservation saved = manual.execute(specialBooking(), null).getFirst();
        saved.setStatus("CANCELLED");
        reservations.saveAndFlush(saved);
        commit();
        assertThatThrownBy(() -> payments.markTripAsPaid(saved.getId(), "operador-test"))
                .isInstanceOf(com.lunaris.ansenuza.domain.exception.DomainValidationException.class);
        assertThat(reservations.findById(saved.getId()).orElseThrow().getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void specialRollbackDoesNotSendConfirmation() {
        manual.execute(specialBooking(), null);
        TestTransaction.flagForRollback();
        TestTransaction.end();
        verifyNoInteractions(messaging, storage);
    }

    @Test
    void concurrentPaymentAttemptsCreateOneAuditEventAndPreserveOnePaymentDate() throws Exception {
        Reservation saved = manual.execute(specialBooking(), null).getFirst();
        commit();
        long eventsBefore = audit.count();
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await();
                return payments.markTripAsPaid(saved.getId(), "operador-uno").getPaymentConfirmedAt();
            });
            var second = executor.submit(() -> {
                start.await();
                return payments.markTripAsPaid(saved.getId(), "operador-dos").getPaymentConfirmedAt();
            });
            start.countDown();
            assertThat(first.get(15, java.util.concurrent.TimeUnit.SECONDS))
                    .isEqualTo(second.get(15, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertThat(audit.count()).isEqualTo(eventsBefore + 1);
        assertThat(reservations.findById(saved.getId()).orElseThrow().getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
    }

    private Reservation specialBooking() {
        Reservation reservation = booking(true);
        reservation.setTripCategory(TripCategory.SPECIAL);
        reservation.setOriginCustom(" De Suardi ");
        reservation.setDestinationCustom("Alta Gracia");
        reservation.setCustomPrice(new BigDecimal("120000.50"));
        reservation.setPassengerCount(4);
        reservation.setPaymentReceiptUrl(null);
        return reservation;
    }

    @BeforeEach
    void successfulMessaging() {
        when(capacity.findForUpdate(anyString())).thenAnswer(call -> new CapacityLock(call.getArgument(0)));
        doAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            call.<Consumer<Boolean>>getArgument(3).accept(true);
            return null;
        })
                .when(messaging).sendTemplate(anyString(), anyString(), anyList(), any());
        doAnswer(call -> { call.<Consumer<Boolean>>getArgument(2).accept(true); return null; })
                .when(messaging).sendText(anyString(), anyString(), any());
        doAnswer(call -> { call.<Consumer<Boolean>>getArgument(4).accept(true); return null; })
                .when(messaging).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        when(storage.store(any(), anyString())).thenReturn(new InvoiceStoragePort.StoredInvoice(
                "https://storage.test/invoice.pdf", "/tmp/invoice.pdf"));
    }

    @Test
    void customAmountsSurviveCreditAndInvoiceRemainsForManualProcessing() {
        Reservation input = booking(true);
        input.getPassenger().setCurrentBalance(new BigDecimal("999999"));
        var saved = service.saveManualReservationFlow(input, null).getFirst();
        commit();
        Reservation stored = reservations.findById(saved.getId()).orElseThrow();
        assertThat(stored.getAmount()).isEqualByComparingTo("12345.67");
        assertThat(stored.getDiscountAmount()).isEqualByComparingTo("321.00");
        assertThat(stored.getExtraAmount()).isEqualByComparingTo("450.50");
        assertThat(stored.getPassenger().getCurrentBalance()).isEqualByComparingTo("999999");
        assertThat(stored.getCompanionNames()).isEqualTo("Juan Pérez");
        assertThat(stored.getInvoiceUrl()).isNull();
        assertThat(stored.getPaymentReceiptUrl()).isEqualTo("https://receipt.test/proof.jpg");
        assertThat(BookingInvoiceAmount.total(List.of(stored))).isEqualByComparingTo("12796.17");
        verifyNoInteractions(pricing, storage);
        assertThat(invoices.findByReservationId(stored.getId())).isEmpty();
    }

    @Test
    void closedWindowUsesLiveChatContactTemplateAndReplySendsDetailsOnlyOnce() {
        Reservation saved = service.saveManualReservationFlow(booking(true), null).getFirst();
        commit();
        var parameters = ArgumentCaptor.forClass(List.class);
        verify(messaging).sendTemplate(eq(saved.getPassenger().getPhone()), eq("contacto_pasajero"), parameters.capture(), any());
        assertThat(parameters.getValue()).containsExactly("Ana");
        verify(messaging, never()).sendText(anyString(), anyString(), any());
        var reply = new PassengerMessageReceived(saved.getPassenger().getPhone());
        events.publishEvent(reply);
        events.publishEvent(reply);
        assertThat(invoices.findByReservationId(saved.getId())).isEmpty();
        verify(messaging).sendText(eq(saved.getPassenger().getPhone()), contains(ManualReservationNotificationService.PROMO), any());
        verify(messaging, never()).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        assertThat(reservations.findById(saved.getId()).orElseThrow().isManualNotificationPending()).isFalse();
    }

    @Test
    void openWindowSendsConsolidatedConfirmationWithoutAnExtraTemplate() {
        Reservation input = booking(false);
        chats.saveAndFlush(ChatMessage.builder().phoneNumber(input.getPassenger().getPhone())
                .messageText("Hola").fromOperator(false)
                .timestamp(com.lunaris.ansenuza.shared.ArgentinaTime.now().minusHours(23)).build());
        Reservation saved = service.saveManualReservationFlow(input, null).getFirst();
        verifyNoInteractions(messaging);
        commit();
        verify(messaging, never()).sendTemplate(anyString(), anyString(), anyList(), any());
        assertThat(reservations.findById(saved.getId()).orElseThrow().isManualNotificationWaitingReply()).isFalse();
        events.publishEvent(new PassengerMessageReceived(input.getPassenger().getPhone()));
        verify(messaging).sendText(eq(input.getPassenger().getPhone()), contains(ManualReservationNotificationService.PROMO), any());
        verifyNoInteractions(storage);
        assertThat(reservations.findById(saved.getId()).orElseThrow().isManualNotificationPending()).isFalse();
    }

    @Test
    void failedHsmRemainsRetryable() {
        doAnswer(call -> { call.<Consumer<Boolean>>getArgument(3).accept(false); return null; })
                .when(messaging).sendTemplate(anyString(), anyString(), anyList(), any());
        Reservation saved = service.saveManualReservationFlow(booking(false), null).getFirst();
        commit();
        Reservation stored = reservations.findById(saved.getId()).orElseThrow();
        assertThat(stored.isManualNotificationPending()).isTrue();
        assertThat(stored.isManualNotificationWaitingReply()).isFalse();
        notifications.deliver(saved.getId(), false);
        verify(messaging, times(2)).sendTemplate(anyString(), anyString(), anyList(), any());
    }

    @Test
    void rolledBackReservationDoesNotIssueInvoiceOrNotify() {
        service.saveManualReservationFlow(booking(true), null);
        TestTransaction.flagForRollback();
        TestTransaction.end();
        verifyNoInteractions(storage, messaging);
    }

    @Test
    void requestedInvoiceWithoutReceiptReportsManualProcessing() {
        Reservation input = booking(true);
        input.setPaymentReceiptUrl(null);
        Reservation saved = service.saveManualReservationFlow(input, null).getFirst();
        commit();
        assertThat(invoices.findByReservationId(saved.getId())).isEmpty();
        verifyNoInteractions(storage);
        verify(messaging).sendTemplate(anyString(), eq("contacto_pasajero"), eq(List.of("Ana")), any());
        events.publishEvent(new PassengerMessageReceived(saved.getPassenger().getPhone()));
        verify(messaging).sendText(anyString(),
                contains("Factura pendiente de emisión y envío por administración"), any());
    }

    @Test
    void operatorUploadsInvoiceWithGroupAmountAndReplyDeliversPdf() {
        Reservation saved = service.saveManualReservationFlow(booking(true), null).getFirst();
        commit();
        clearInvocations(messaging);
        Invoice invoice = uploadManually(saved);
        verify(messaging, never()).sendTemplate(anyString(), anyString(), anyList(), any());
        verify(messaging, never()).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        assertThat(invoice.getAmount()).isEqualByComparingTo("12796.17");
        assertThat(reservations.findById(saved.getId()).orElseThrow().getInvoiceUrl())
                .contains("/public/invoices/");
        events.publishEvent(new PassengerMessageReceived(saved.getPassenger().getPhone()));
        verify(messaging).sendDocumentUrl(anyString(), contains("/public/invoices/"), eq("Factura.pdf"), anyString(), any());
        assertThat(invoices.findById(invoice.getId()).orElseThrow().getSentViaWhatsapp()).isTrue();
    }

    @Test
    void roundTripPreservesTotalIncludingDiscountAndExtras() {
        Reservation input = booking(true);
        input.setRoundTrip(true);
        input.setTripType(TripType.OPEN_RETURN);
        var legs = service.saveManualReservationFlow(input, null);
        commit();
        assertThat(legs).hasSize(2);
        var group = reservations.findReservationGroup(legs.getFirst().getBookingGroupCode());
        assertThat(BookingInvoiceAmount.total(group)).isEqualByComparingTo("12796.17");
        assertThat(group.stream().map(Reservation::getDiscountAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo("321.00");
        assertThat(group).allMatch(r -> r.getInvoiceUrl() == null);
        verifyNoInteractions(storage);
        Invoice invoice = uploadManually(legs.getFirst());
        assertThat(invoice.getAmount()).isEqualByComparingTo("12796.17");
        assertThat(reservations.findReservationGroup(legs.getFirst().getBookingGroupCode()))
                .allMatch(r -> r.getInvoiceUrl() != null);
    }

    @Test
    void manualUseCaseNormalizesPhoneAndKeepsExplicitDirectionAndZeroAmount() {
        Reservation input = booking(false);
        String canonical = input.getPassenger().getPhone();
        input.getPassenger().setPhone("+54 9 " + canonical.substring(2));
        input.setAmount(BigDecimal.ZERO);
        input.setExtraAmount(BigDecimal.ZERO);
        input.setRouteDirection("VUELTA");
        Reservation saved = manual.execute(input, null).getFirst();
        commit();
        Reservation stored = reservations.findById(saved.getId()).orElseThrow();
        assertThat(stored.getPassenger().getPhone()).isEqualTo(canonical);
        assertThat(stored.getAmount()).isZero();
        assertThat(stored.getRouteDirection()).isEqualTo("VUELTA");
        assertThat(stored.getRequiresInvoice()).isTrue();
        verifyNoInteractions(pricing, storage);
    }

    @Test
    void missingAmountUsesPricingAndRejectsNegativeOverride() {
        Reservation input = booking(false);
        input.setAmount(null);
        when(pricing.calculateReservationAmount("Morteros", "Córdoba", false, 2))
                .thenReturn(new BigDecimal("9000.00"));
        assertThat(service.saveManualReservationFlow(input, null).getFirst().getAmount())
                .isEqualByComparingTo("9000");
        Reservation invalid = booking(false);
        invalid.setExtraAmount(new BigDecimal("-1"));
        assertThatThrownBy(() -> service.saveManualReservationFlow(invalid, null))
                .isInstanceOf(com.lunaris.ansenuza.domain.exception.DomainValidationException.class);
    }

    @Test
    void expiredWindowUsesTemplateAndFailedDocumentRemainsPending() {
        Reservation input = booking(true);
        chats.saveAndFlush(ChatMessage.builder().phoneNumber(input.getPassenger().getPhone())
                .messageText("Hola").fromOperator(false)
                .timestamp(com.lunaris.ansenuza.shared.ArgentinaTime.now().minusHours(25)).build());
        Reservation saved = service.saveManualReservationFlow(input, null).getFirst();
        commit();
        verify(messaging).sendTemplate(anyString(), anyString(), anyList(), any());
        uploadManually(saved);
        doAnswer(call -> { call.<Consumer<Boolean>>getArgument(4).accept(false); return null; })
                .when(messaging).sendDocumentUrl(anyString(), anyString(), anyString(), anyString(), any());
        events.publishEvent(new PassengerMessageReceived(input.getPassenger().getPhone()));
        assertThat(reservations.findById(saved.getId()).orElseThrow().isManualNotificationPending()).isTrue();
    }

    private Invoice uploadManually(Reservation reservation) {
        var group = reservations.findReservationGroup(reservation.getBookingGroupCode());
        group.forEach(leg -> leg.setPaymentVerified(true));
        reservations.saveAllAndFlush(group);
        return invoicing.issue(reservation.getId(), new byte[] {37, 80, 68, 70});
    }

    private Reservation booking(boolean invoice) {
        Passenger passenger = passengers.saveAndFlush(Passenger.builder().firstName("Ana").lastName("Pérez")
                .phone("54351" + String.format("%07d", ++nextPhone)).cuil("27123456789").build());
        return Reservation.builder().passenger(passenger).pickupLocality("Morteros").destination("Córdoba")
                .pickupAddress("Belgrano 100").travelDate(LocalDate.of(2030, 1, 2).plusDays(nextPhone)).departureSchedule("08:00")
                .passengerCount(2).companionNames("Juan Pérez").roundTrip(false).tripType(TripType.ONE_WAY)
                .amount(new BigDecimal("12345.67")).discountAmount(new BigDecimal("321.00"))
                .extraAmount(new BigDecimal("450.50")).paymentVerified(false).requiresInvoice(invoice)
                .paymentReceiptUrl("https://receipt.test/proof.jpg").build();
    }

    private void commit() {
        TestTransaction.flagForCommit();
        TestTransaction.end();
    }

    @Test
    void receiptCreatesOneUnreadAndBroadcastsOnlyAfterCommit() {
        String phone = "5493562123400";
        var storagePort = mock(com.lunaris.ansenuza.application.port.ReceiptStoragePort.class);
        when(storagePort.downloadAndSaveReceipt("media")).thenReturn("https://example.org/receipt.jpg");
        var receipts = new ProcessPaymentReceiptUseCase(passengers, reservations, storagePort, messaging,
                liveChat, mock(SameDayBookingPolicy.class), service, mock(PersistPaymentReceiptUseCase.class), pricing);
        events.publishEvent(new PassengerMessageReceived(phone));
        receipts.execute(phone, "media");
        verifyNoInteractions(socket);
        commit();
        assertThat(conversations.findByPhoneNumber(phone).orElseThrow().getUnreadCount()).isOne();
        verify(socket).convertAndSend(eq("/topic/messages/" + phone), any(ChatMessage.class));
    }
}
