package com.lunaris.ansenuza.infrastructure.web.dto.reservation;

import com.lunaris.ansenuza.domain.model.TripCategory;
import com.lunaris.ansenuza.domain.model.PaymentStatus;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import lombok.Getter;
import lombok.Setter;

/** Campos opcionales del operador; null en amount solicita la tarifa vigente. */
@Getter
@Setter
public class ManualReservationOptions {
    public enum Operation { CREATE, EDIT }

    private Operation operation;
    private java.util.UUID draftId;
    private java.util.UUID idempotencyKey;
    private String bookingGroupCode;
    private java.util.UUID reservationId;

    public boolean hasIdentity() {
        return operation != null || draftId != null || idempotencyKey != null || bookingGroupCode != null;
    }

    public void initializeIdentity() {
        if (operation == null) operation = reservationId == null ? Operation.CREATE : Operation.EDIT;
        if (draftId == null) draftId = java.util.UUID.randomUUID();
        if (idempotencyKey == null) idempotencyKey = draftId;
    }

    public void validateIdentity() {
        if (operation == null || (operation == Operation.EDIT
                ? reservationId == null || bookingGroupCode == null || bookingGroupCode.isBlank()
                : reservationId != null || bookingGroupCode != null && !bookingGroupCode.isBlank())) {
            throw new com.lunaris.ansenuza.domain.exception.DomainValidationException(
                    "Revisá la operación, la reserva y el grupo indicados.");
        }
        if (operation == Operation.CREATE) bookingGroupCode = null;
    }
    private Boolean paymentVerified;
    private String paymentReceiptUrl;
    @NotNull
    private TripCategory tripCategory =
            TripCategory.REGULAR;
    @Size(max = 100)
    private String originCustom;
    @Size(max = 100)
    private String destinationCustom;
    @Digits(integer = 8, fraction = 2)
    @DecimalMin(value = "0", inclusive = false)
    private BigDecimal customPrice;
    private boolean customPriceIsTotal;
    private Boolean specialWhatsappAllowed;
    @NotNull
    private PaymentStatus paymentStatus =
            PaymentStatus.PENDING;
    private BigDecimal amount;
    private BigDecimal discountAmount;
    private BigDecimal extraAmount;
    @Size(max = 500)
    private String companionNames;
    private String routeDirection;
    private String notes;
    private String returnDepartureSchedule;
}
