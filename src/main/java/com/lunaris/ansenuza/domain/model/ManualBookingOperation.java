package com.lunaris.ansenuza.domain.model;

import jakarta.persistence.*;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "manual_booking_operations")
@Getter
@Setter
public class ManualBookingOperation {
    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    @PrePersist
    void ensureId() {
        if (id == null) id = UUID.randomUUID();
    }

    @Column(name = "draft_id", nullable = false, unique = true)
    private UUID draftId;
    @Column(name = "idempotency_key", nullable = false, unique = true)
    private UUID idempotencyKey;
    private String sourcePhone;
    private String operationIdentity;
    @Column(columnDefinition = "text")
    private String content;
    private String requestHash;
    private UUID resultId;
}
