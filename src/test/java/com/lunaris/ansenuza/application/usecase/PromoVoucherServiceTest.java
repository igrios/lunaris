package com.lunaris.ansenuza.application.usecase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunaris.ansenuza.application.usecase.PromoVoucherService.Registration;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.model.PromoVoucher;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.repository.LocalityRepository;
import com.lunaris.ansenuza.domain.repository.PromoVoucherRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PromoVoucherServiceTest {
    private final PromoVoucherRepository vouchers = mock(PromoVoucherRepository.class);
    private final CreateManualReservationUseCase manual = mock(CreateManualReservationUseCase.class);
    private final org.springframework.context.ApplicationEventPublisher events =
            mock(org.springframework.context.ApplicationEventPublisher.class);
    private final PromoVoucherService service = new PromoVoucherService(vouchers, manual,
            mock(LocalityRepository.class), mock(ScheduleService.class), mock(ReservationRepository.class), events);

    @Test
    void rejectsInvalidAmountsAndReceiptUrlsBeforeAllocatingNumber() {
        assertThatThrownBy(() -> service.register(input("100.001", null)))
                .isInstanceOf(DomainValidationException.class).hasMessageContaining("decimales");
        assertThatThrownBy(() -> service.register(input("100", "javascript:alert(1)")))
                .isInstanceOf(DomainValidationException.class).hasMessageContaining("URL");
        verifyNoInteractions(vouchers, manual);
    }

    @Test
    void cancelledVoucherCannotCreateATrip() {
        var promo = PromoVoucher.builder().number("LUN-PROMO-000001").build();
        promo.cancel();
        when(vouchers.findByNumberForUpdate(promo.getNumber())).thenReturn(Optional.of(promo));

        assertThatThrownBy(() -> service.redeem(promo.getNumber(), new Reservation(), null))
                .isInstanceOf(DomainValidationException.class).hasMessageContaining("ya no está disponible");
        verifyNoInteractions(manual);
    }

    @Test
    void transfersOnceAndPreservesOriginalHolderAndAudit() {
        var promo = PromoVoucher.builder().number("LUN-PROMO-000001")
                .firstName("Ana").lastName("Pérez").phone("5493511234567").cuil("12345678")
                .benefitReason("Concurso").paidAmount(new BigDecimal("100")).build();
        when(vouchers.findByNumberForUpdate(promo.getNumber())).thenReturn(Optional.of(promo));
        var input = new PromoVoucherService.TransferRequest("Eva", "Sosa", "3511234568", "23456789");

        service.transfer(promo.getNumber(), input, "operador");
        service.transfer(promo.getNumber(), input, "operador");

        assertThat(promo.getFirstName()).isEqualTo("Ana");
        assertThat(promo.getBeneficiary().firstName()).isEqualTo("Eva");
        assertThat(promo.getTransfers()).singleElement().satisfies(row -> {
            assertThat(row.actor()).isEqualTo("operador");
            assertThat(row.transferredAt()).isNotNull();
        });
        verify(events).publishEvent(new PromoVoucherService.Assigned(promo.getNumber(),
                "543511234568", "Eva", "Concurso", new BigDecimal("100")));

        promo.cancel();
        assertThatThrownBy(() -> service.transfer(promo.getNumber(), input, "operador"))
                .isInstanceOf(DomainValidationException.class);
    }

    private Registration input(String amount, String receipt) {
        return new Registration("Ana", "Pérez", "3511234567", "12345678", new BigDecimal(amount), receipt, null);
    }
}
