package com.lunaris.ansenuza.domain.repository;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import com.lunaris.ansenuza.domain.model.ChatMessage;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {
    boolean existsByIdAndPhoneNumber(Long id, String phoneNumber);
    int countByPhoneNumberAndFromOperatorFalseAndIdGreaterThan(String phoneNumber, long id);

    @org.springframework.data.jpa.repository.Query("select c.id from ChatConversation c where c.phoneNumber = :phone")
    Optional<Long> conversationId(String phone);
    
    // Trae el historial de mensajes de un teléfono ordenado del más viejo al más nuevo
    List<ChatMessage> findByPhoneNumberOrderByTimestampAsc(String phoneNumber);

    Optional<ChatMessage> findFirstByPhoneNumberAndFromOperatorFalseOrderByTimestampDesc(String phoneNumber);

    Optional<ChatMessage> findFirstByPhoneNumberAndFromOperatorFalseOrderByTimestampDescIdDesc(String phoneNumber);
}
