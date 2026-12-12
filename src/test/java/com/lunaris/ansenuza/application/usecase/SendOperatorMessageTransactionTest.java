package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.application.port.ChatbotTelemetryPort;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.model.ConversationSession;
import com.lunaris.ansenuza.domain.model.service.WhatsAppConversationWindowService;
import com.lunaris.ansenuza.domain.repository.ChatMessageRepository;
import com.lunaris.ansenuza.domain.repository.ConversationSessionRepository;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({ChatInboxService.class, SendOperatorMessageUseCase.class, TakeOverConversationUseCase.class,
        AssistedChatService.class, WhatsAppConversationWindowService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SendOperatorMessageTransactionTest {
    @Autowired ChatInboxService inbox;
    @Autowired com.lunaris.ansenuza.domain.repository.ChatConversationRepository conversations;
    @Autowired SendOperatorMessageUseCase useCase;
    @Autowired ConversationSessionRepository sessions;
    @Autowired ChatMessageRepository messages;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoBean WhatsAppService whatsApp;
    @MockitoBean ChatbotTelemetryPort telemetry;

    @Test
    void createsHumanSessionAndHistoryBeforeDispatchingAfterCommit() {
        String phone = "5493562123401";
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var saved = useCase.execute("+54 9 (3562) 123-401", " Hola, confirmamos el traslado ");
            assertThat(saved.getId()).isNotNull();
            assertThat(saved.isFromOperator()).isTrue();
            var session = sessions.findByPhoneNumber(phone).orElseThrow();
            assertThat(session.isBotPaused()).isTrue();
            assertThat(session.isManuallyPaused()).isTrue();
            assertThat(session.getCurrentStep()).isEqualTo("START");
            verifyNoInteractions(whatsApp);
        });
        assertThat(messages.findByPhoneNumberOrderByTimestampAsc(phone)).hasSize(1);
        verify(whatsApp).sendMessage(phone, "Hola, confirmamos el traslado");
    }

    @Test
    void rollbackDoesNotLeaveSessionOrHistoryAndDoesNotSend() {
        String phone = "5493562123402";
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            useCase.execute(phone, "Este mensaje se revierte");
            tx.setRollbackOnly();
        });
        assertThat(sessions.findByPhoneNumber(phone)).isEmpty();
        assertThat(messages.findByPhoneNumberOrderByTimestampAsc(phone)).isEmpty();
        assertThat(conversations.findByPhoneNumber(phone)).isEmpty();
        verifyNoInteractions(whatsApp);
    }

    @Test
    void existingManuallyPausedSessionIsReused() {
        String phone = "5493562123403";
        var session = sessions.saveAndFlush(ConversationSession.builder().phoneNumber(phone)
                .currentStep("ASK_DATE").botPaused(true).manuallyPaused(true).build());
        useCase.execute(phone, "Hola");
        useCase.execute(phone, "Confirmamos");
        var existing = sessions.findByPhoneNumber(phone).orElseThrow();
        assertThat(existing.getId()).isEqualTo(session.getId());
        assertThat(existing.getCurrentStep()).isEqualTo("ASK_DATE");
        assertThat(messages.findByPhoneNumberOrderByTimestampAsc(phone)).hasSize(2);
        verify(whatsApp).sendMessage(phone, "Hola");
        verify(whatsApp).sendMessage(phone, "Confirmamos");
    }

    @Test
    void existingExpiredUnmanagedSessionIsRejectedWithoutHistoryOrDelivery() {
        String phone = "5493562123404";
        sessions.saveAndFlush(ConversationSession.builder().phoneNumber(phone).currentStep("START").build());
        assertThatThrownBy(() -> useCase.execute(phone, "Hola")).isInstanceOf(DomainValidationException.class);
        assertThat(messages.findByPhoneNumberOrderByTimestampAsc(phone)).isEmpty();
        verifyNoInteractions(whatsApp);
    }

    @Test
    void invalidInputDoesNotCreateConversation() {
        assertThatThrownBy(() -> useCase.execute("5493562123405", " "))
                .isInstanceOf(DomainValidationException.class);
        assertThatThrownBy(() -> useCase.execute("9", "Hola"))
                .isInstanceOf(DomainValidationException.class);
        assertThat(sessions.findByPhoneNumber("5493562123405")).isEmpty();
        verifyNoInteractions(whatsApp);
    }

    @Test
    void reopensAfterResolutionWithoutLosingNewerMessagesOrChangingPause() {
        String phone = "5493562123498";
        sessions.saveAndFlush(ConversationSession.builder().phoneNumber(phone)
                .botPaused(true).manuallyPaused(true).build());
        var first = inbox.append(phone, "primero", false);
        var chat = conversations.findByPhoneNumber(phone).orElseThrow();
        long id = chat.getId();
        assertThat(chat.getUnreadCount()).isOne();
        assertThat(inbox.resolve(id, first.getId(), "Ana")).isTrue();
        assertThat(conversations.findById(id).orElseThrow().getResolvedBy()).isEqualTo("Ana");
        var second = inbox.append(phone, "segundo", false);
        chat = conversations.findById(id).orElseThrow();
        assertThat(chat.getStatus().name()).isEqualTo("OPEN");
        assertThat(chat.getResolvedAt()).isNull();
        assertThat(chat.getResolvedBy()).isNull();
        assertThat(chat.getUnreadCount()).isOne();
        var third = inbox.append(phone, "tercero", false);
        assertThat(inbox.resolve(id, second.getId(), "Ana")).isFalse();
        inbox.read(id, second.getId());
        inbox.read(id, first.getId());
        var reply = useCase.execute(phone, "respuesta");
        chat = conversations.findById(id).orElseThrow();
        assertThat(chat.getUnreadCount()).isOne();
        assertThat(chat.getLastReadMessageId()).isEqualTo(second.getId());
        assertThat(chat.getLastMessageId()).isEqualTo(reply.getId());
        inbox.read(id, third.getId());
        assertThat(conversations.findById(id).orElseThrow().getUnreadCount()).isZero();
        assertThat(inbox.resolve(id, reply.getId(), "Ana")).isTrue();
        inbox.reopen(id);
        assertThat(conversations.findById(id).orElseThrow().getStatus().name()).isEqualTo("OPEN");
        assertThat(sessions.findByPhoneNumber(phone).orElseThrow().isManuallyPaused()).isTrue();
    }

    @Test
    void monitorFiltersAndPagesHistoryEvenAfterSessionDeletion() {
        String phone = "5493562123499";
        var session = sessions.saveAndFlush(ConversationSession.builder().phoneNumber(phone)
                .passengerName("Luz Herrera").botPaused(true).manuallyPaused(false).build());
        inbox.append(phone, "Consulta Córdoba", false);
        var chat = conversations.findByPhoneNumber(phone).orElseThrow();
        var rows = sessions.findMonitorRows("MUTED", "herrERA", 10, 0);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getManuallyPaused()).isFalse();
        assertThat(rows.getFirst().getLastMessageAt()).isNotNull();
        sessions.delete(session);
        assertThat(sessions.findMonitorRows("MUTED", phone, 10, 0)).isEmpty();
        assertThat(sessions.findMonitorRows("UNREAD", "córdoba", 10, 0)).hasSize(1);
        assertThat(sessions.findMonitorRows("OPEN", phone, 1, 1)).isEmpty();
        inbox.resolve(chat.getId(), chat.getLastMessageId(), "Ana");
        assertThat(sessions.findMonitorRows("OPEN", phone, 10, 0)).isEmpty();
        assertThat(sessions.findMonitorRows("RESOLVED", phone, 10, 0)).hasSize(1);
        inbox.append(phone, "Otra consulta", false);
        assertThat(sessions.findMonitorRows("ALL", "", 1, 0).getFirst().getPhoneNumber()).isEqualTo(phone);
    }

    @Test
    void simultaneousIncomingMessagesKeepEveryUnreadAndTheLatestId() throws Exception {
        String phone = "5493562123496";
        inbox.append(phone, "inicial", false);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var writes = java.util.stream.IntStream.range(0, 6)
                    .mapToObj(i -> pool.submit(() -> inbox.append(phone, "mensaje " + i, false).getId()))
                    .toList();
            long latestId = 0;
            for (var write : writes) {
                latestId = Math.max(latestId, write.get(15, java.util.concurrent.TimeUnit.SECONDS));
            }
            var chat = conversations.findByPhoneNumber(phone).orElseThrow();
            assertThat(chat.getUnreadCount()).isEqualTo(7);
            assertThat(chat.getLastMessageId()).isEqualTo(latestId);
        }
    }
}
