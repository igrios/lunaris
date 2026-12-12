package com.lunaris.ansenuza.domain.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import com.lunaris.ansenuza.domain.model.ConversationSession;

public interface ConversationSessionRepository
        extends JpaRepository<ConversationSession, Long> {

    interface MonitorRow {
        Long getId();
        Long getConversationId();
        String getStatus();
        int getUnreadCount();
        boolean getManuallyPaused();
        Long getLastMessageId();
        LocalDateTime getLastMessageAt();
        String getPhoneNumber();
        String getPassengerName();
        String getCurrentStep();
        boolean getBotPaused();
        LocalDateTime getLastInteraction();
        String getLastMessage();
        String getTripCategory();
        String getOriginCustom();
        String getDestinationCustom();
        java.time.LocalDate getTravelDate();
        Integer getPassengerCount();
        java.math.BigDecimal getCustomPrice();
        String getInquiryMessage();
    }

    @org.springframework.data.jpa.repository.Query(value = """
        SELECT s.id AS id, phones.phone_number AS phoneNumber, c.id AS conversationId,
               COALESCE(c.status, 'OPEN') AS status, COALESCE(c.unread_count, 0) AS unreadCount,
               COALESCE(s.manually_paused, false) AS manuallyPaused,
               m.id AS lastMessageId, COALESCE(c.last_message_at, m.timestamp, s.last_interaction) AS lastMessageAt,
               COALESCE(NULLIF(TRIM(CONCAT(CONCAT(p.first_name, ' '), p.last_name)), ''),
                        s.passenger_name, 'Cliente Anónimo') AS passengerName,
               s.current_step AS currentStep, COALESCE(s.bot_paused, false) AS botPaused,
               s.last_interaction AS lastInteraction, m.message_text AS lastMessage,
               s.trip_category AS tripCategory, s.origin_custom AS originCustom,
               s.destination_custom AS destinationCustom, s.travel_date AS travelDate,
               s.passenger_count AS passengerCount, s.custom_price AS customPrice,
               i.message AS inquiryMessage
        FROM (SELECT phone_number FROM chat_conversations
              UNION SELECT phone_number FROM conversation_sessions) phones
        LEFT JOIN chat_conversations c ON c.phone_number = phones.phone_number
        LEFT JOIN conversation_sessions s ON s.phone_number = phones.phone_number
        LEFT JOIN passengers p ON p.id = (SELECT p2.id FROM passengers p2
            WHERE p2.phone = phones.phone_number ORDER BY p2.id LIMIT 1)
        LEFT JOIN chat_messages m ON m.id = COALESCE(c.last_message_id,
            (SELECT m2.id FROM chat_messages m2 WHERE m2.phone_number = phones.phone_number
             ORDER BY m2.timestamp DESC, m2.id DESC LIMIT 1))
        LEFT JOIN inquiries i ON i.id = (SELECT i2.id FROM inquiries i2
            WHERE i2.phone = phones.phone_number AND i2.status = 'PENDING'
            ORDER BY i2.created_at DESC, i2.id DESC LIMIT 1)
        WHERE (:filter = 'ALL' OR :filter = COALESCE(c.status, 'OPEN')
            OR (:filter = 'UNREAD' AND c.unread_count > 0)
            OR (:filter = 'MUTED' AND s.bot_paused = true))
          AND (:term = '' OR POSITION(:term IN phones.phone_number) > 0
            OR POSITION(LOWER(:term) IN LOWER(COALESCE(NULLIF(TRIM(CONCAT(CONCAT(p.first_name, ' '), p.last_name)), ''),
                        s.passenger_name, 'Cliente Anónimo'))) > 0
            OR POSITION(LOWER(:term) IN LOWER(m.message_text)) > 0)
        ORDER BY COALESCE(c.last_message_at, m.timestamp, s.last_interaction) DESC NULLS LAST,
                 c.id DESC NULLS LAST, s.id DESC
        LIMIT :limitRows OFFSET :skipRows
        """, nativeQuery = true)
    List<MonitorRow> findMonitorRows(String filter, String term, int limitRows, long skipRows);

    default List<MonitorRow> findMonitorRows() {
        return findMonitorRows("OPEN", "", 40, 0);
    }

    Optional<ConversationSession>
    findByPhoneNumber(String phoneNumber);

    // 🧹 Sesiones del bot abandonadas: sin actividad reciente y que NO estén en manos de un operador.
    List<ConversationSession>
    findByBotPausedFalseAndLastInteractionBefore(LocalDateTime cutoff);
}