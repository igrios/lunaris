package com.lunaris.ansenuza.application.usecase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lunaris.ansenuza.domain.exception.DomainValidationException;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import com.lunaris.ansenuza.domain.model.Invoice;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.repository.InvoiceRepository;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import jakarta.persistence.EntityManager;

@DataJpaTest
@Import(InvoicePersistenceService.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:invoice-persistence;DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class InvoicePersistenceServiceTest {

    @Autowired private InvoicePersistenceService service;
    @Autowired private InvoiceRepository invoices;
    @Autowired private PassengerRepository passengers;
    @Autowired private ReservationRepository reservations;
    @Autowired private EntityManager entityManager;

    @Test
    void updatesManagedInvoiceWithoutCreatingOrMergingAnotherRow() {
        Passenger passenger = passengers.saveAndFlush(Passenger.builder()
                .firstName("Ana").lastName("Pérez").phone("543511112222").build());
        Reservation reservation = reservations.saveAndFlush(Reservation.builder()
                .passenger(passenger).travelDate(LocalDate.of(2026, 9, 15))
                .pickupLocality("Morteros").destination("Córdoba")
                .amount(new BigDecimal("10000.00"))
                .paymentVerified(true).status("CONFIRMED").build());
        InvoicePersistenceService.InvoiceData original = data(
                reservation, "F-2026-00001", "/invoice/old.pdf");
        Invoice created = service.persistUploadedInvoice(original);
        entityManager.clear();

        Invoice updated = service.persistUploadedInvoice(data(
                reservation, "F-2026-99999", "/invoice/new.pdf"));
        entityManager.flush();

        assertThat(updated.getId()).isEqualTo(created.getId());
        assertThat(updated.getInvoiceNumber()).isEqualTo("F-2026-00001");
        assertThat(updated.getPdfUrl()).isEqualTo("/invoice/new.pdf");
        assertThat(invoices.count()).isEqualTo(1);
    }

    @Test
    void rejectsDivergentAmountsAndRequiresCompleteBalance() {
        Passenger passenger = passengers.saveAndFlush(Passenger.builder()
                .firstName("Eva").lastName("Díaz").phone("543511112223").build());
        Reservation reservation = reservations.saveAndFlush(Reservation.builder()
                .passenger(passenger).travelDate(LocalDate.of(2026, 12, 15))
                .pickupLocality("Morteros").destination("Córdoba")
                .amount(new BigDecimal("10000.00"))
                .paymentVerified(true).status("CONFIRMED").build());
        var adjusted = new BigDecimal("12500.50");
        var upload = new InvoicePersistenceService.InvoiceData(
                reservation.getId(), "F-2026-00002", "Eva Díaz", "27123456789", adjusted, "/invoice/new.pdf");

        service.updateBillingAmount(reservation.getId(), adjusted, true);
        entityManager.flush();
        entityManager.clear();
        var saved = reservations.findById(reservation.getId()).orElseThrow();
        assertThat(saved.isBillingPaymentPartial()).isTrue();
        assertThat(saved.getAmount()).isEqualByComparingTo("10000.00");
        assertThat(saved.getBillingAmount()).isEqualByComparingTo(adjusted);
        assertThatThrownBy(() -> service.persistUploadedInvoice(upload))
                .isInstanceOf(DomainValidationException.class)
                .hasMessageContaining("saldo pendiente");

        assertThatThrownBy(() -> service.updateBillingAmount(reservation.getId(), adjusted, false))
                .isInstanceOf(DomainValidationException.class)
                .hasMessageContaining("no coincide con el pago aprobado");
        service.updateBillingAmount(reservation.getId(), new BigDecimal("10000"), false);
        entityManager.flush();
        Invoice issued = service.persistUploadedInvoice(data(reservation, "F-2026-00002", "/invoice/new.pdf"));
        assertThat(issued.getAmount()).isEqualByComparingTo("10000");
        assertThatThrownBy(() -> service.updateBillingAmount(reservation.getId(), adjusted, false))
                .isInstanceOf(DomainValidationException.class)
                .hasMessageContaining("factura registrada");
    }

    private InvoicePersistenceService.InvoiceData data(
            Reservation reservation, String number, String url) {
        return new InvoicePersistenceService.InvoiceData(
                reservation.getId(), number, "Ana Pérez", "27123456789",
                new BigDecimal("10000.00"), url);
    }
}
