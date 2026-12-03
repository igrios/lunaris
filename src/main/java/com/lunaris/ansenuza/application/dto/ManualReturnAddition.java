package com.lunaris.ansenuza.application.dto;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;

public record ManualReturnAddition(
        Integer expectedRevision,
        String operationId,
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate returnDate,
        String returnTime,
        @NotNull @PositiveOrZero @Digits(integer = 8, fraction = 2) BigDecimal returnAmount,
        @Size(max = 500) String returnNotes) {

    public UpdateReservationRequest request() {
        return new UpdateReservationRequest(expectedRevision, operationId,
                new ReturnChangeRequest(ReturnAction.ADD, null, ReturnMode.SCHEDULED, returnDate, returnTime, null),
                null);
    }
}
