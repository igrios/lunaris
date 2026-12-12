package com.lunaris.ansenuza.domain.model;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import lombok.Getter;

@Entity
@Table(name = "chat_conversations")
@Getter
public class ChatConversation {
    public enum Status { OPEN, RESOLVED }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, unique = true, length = 30)
    private String phoneNumber;
    @Enumerated(EnumType.STRING)
    @org.hibernate.annotations.JdbcTypeCode(java.sql.Types.VARCHAR)
    @Column(nullable = false, length = 16)
    private Status status;
    private LocalDateTime lastMessageAt;
    private Long lastMessageId;
    private int unreadCount;
    private Long lastReadMessageId;
    private LocalDateTime resolvedAt;
    private String resolvedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public void recordMessage(ChatMessage message) {
        lastMessageAt = message.getTimestamp();
        lastMessageId = message.getId();
        updatedAt = lastMessageAt;
        if (!message.isFromOperator()) {
            unreadCount++;
            reopen(updatedAt);
        }
    }

    public void markRead(long seen, int remaining, LocalDateTime now) {
        lastReadMessageId = seen;
        unreadCount = remaining;
        updatedAt = now;
    }

    public void resolve(String operator, LocalDateTime now) {
        status = Status.RESOLVED;
        resolvedBy = operator;
        resolvedAt = updatedAt = now;
        lastReadMessageId = lastMessageId;
        unreadCount = 0;
    }

    public void reopen(LocalDateTime now) {
        status = Status.OPEN;
        resolvedBy = null;
        resolvedAt = null;
        updatedAt = now;
    }
}
