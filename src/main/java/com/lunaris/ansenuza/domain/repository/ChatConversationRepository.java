package com.lunaris.ansenuza.domain.repository;

import com.lunaris.ansenuza.domain.model.ChatConversation;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.data.jpa.repository.*;

public interface ChatConversationRepository extends JpaRepository<ChatConversation, Long> {
    @Modifying
    @Query("""
        insert into ChatConversation (phoneNumber, status, unreadCount, createdAt, updatedAt)
        values (:phone, OPEN, 0, :now, :now)
        on conflict (phoneNumber) do nothing
        """)
    void ensureExists(String phone, LocalDateTime now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ChatConversation> findLockedByPhoneNumber(String phoneNumber);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ChatConversation> findLockedById(Long id);

    Optional<ChatConversation> findByPhoneNumber(String phoneNumber);
}
