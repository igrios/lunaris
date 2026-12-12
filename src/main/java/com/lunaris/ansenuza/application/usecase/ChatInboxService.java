package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.model.ChatConversation;
import com.lunaris.ansenuza.domain.model.ChatMessage;
import com.lunaris.ansenuza.domain.repository.ChatConversationRepository;
import com.lunaris.ansenuza.domain.repository.ChatMessageRepository;
import com.lunaris.ansenuza.domain.repository.ConversationSessionRepository;
import com.lunaris.ansenuza.shared.ArgentinaTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional
public class ChatInboxService {
    private final ChatConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final ApplicationEventPublisher events;
    private final ConversationSessionRepository sessions;

    public boolean resolveSession(long sessionId, String operator) {
        var session = sessions.findById(sessionId)
                .orElseThrow(() -> new DomainValidationException("La sesión ya no está disponible."));
        String phone = session.getPhoneNumber();
        var chat = lockOrCreate(phone);
        return resolve(chat.getId(), null, operator);
    }

    public record Changed(ChatMessage message) {}

    // Serializar por teléfono antes de asignar el ID evita que una lectura adelante a un envío.
    public ChatMessage append(String phone, String text, boolean operator) {
        var chat = lockOrCreate(phone);
        var message = messages.saveAndFlush(ChatMessage.builder()
                .phoneNumber(phone).messageText(text).fromOperator(operator)
                .timestamp(ArgentinaTime.now()).build());
        chat.recordMessage(message);
        events.publishEvent(new Changed(message));
        return message;
    }

    // El chat pudo abrirse antes del primer mensaje y todavía no tener ID de bandeja.
    public void readByPhone(String phone, long seen) {
        read(messages.conversationId(phone)
                .orElseThrow(() -> new DomainValidationException("Conversación inexistente.")), seen);
    }

    public void read(long id, long seen) {
        var chat = lock(id);
        if (chat.getLastReadMessageId() != null && seen <= chat.getLastReadMessageId()) return;
        String phone = chat.getPhoneNumber();
        if (!messages.existsByIdAndPhoneNumber(seen, phone)) {
            throw new DomainValidationException("El mensaje no pertenece a esta conversación.");
        }
        int remaining = messages.countByPhoneNumberAndFromOperatorFalseAndIdGreaterThan(phone, seen);
        chat.markRead(seen, remaining, ArgentinaTime.now());
        events.publishEvent(new Changed(null));
    }

    public boolean resolve(long id, Long seen, String operator) {
        var chat = lock(id);
        if (!Objects.equals(chat.getLastMessageId(), seen)) return false;
        if (chat.getStatus() == ChatConversation.Status.OPEN) {
            chat.resolve(operator, ArgentinaTime.now());
            events.publishEvent(new Changed(null));
        }
        return true;
    }

    public void reopen(long id) {
        var chat = lock(id);
        if (chat.getStatus() == ChatConversation.Status.RESOLVED) {
            chat.reopen(ArgentinaTime.now());
            events.publishEvent(new Changed(null));
        }
    }

    private ChatConversation lockOrCreate(String phone) {
        return conversations.findLockedByPhoneNumber(phone).orElseGet(() -> {
            conversations.ensureExists(phone, ArgentinaTime.now());
            return conversations.findLockedByPhoneNumber(phone).orElseThrow();
        });
    }

    private ChatConversation lock(long id) {
        return conversations.findLockedById(id)
                .orElseThrow(() -> new DomainValidationException("Conversación inexistente."));
    }
}
