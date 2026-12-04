package com.lunaris.ansenuza.application.usecase;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.lunaris.ansenuza.domain.model.Invoice;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount;
import com.lunaris.ansenuza.domain.model.service.ReservationUpdateCapacityService;
import com.lunaris.ansenuza.domain.exception.AgendaTripNotFoundException;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.repository.InvoiceRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import java.util.List;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class InvoicePersistenceService {

    private final InvoiceRepository invoiceRepository;
    private final EntityManager entityManager;
    private final ReservationRepository reservations;

    @Transactional(readOnly = true)
    public Optional<String> findInvoiceNumber(UUID reservationId) {
        return invoiceRepository.findByReservationId(reservationId)
                .map(Invoice::getInvoiceNumber);
    }

    @Transactional
    public Invoice persistUploadedInvoice(InvoiceData data) {
        var group = lockBillingGroup(data.reservationId());
        if (group.stream().noneMatch(r -> data.reservationId().equals(r.getId())
                && ReservationUpdateCapacityService.active(r))) {
            throw new DomainValidationException("No se puede facturar un tramo cancelado.");
        }
        group = group.stream().filter(ReservationUpdateCapacityService::active).toList();
        if (group.stream().anyMatch(r -> !r.isPaymentValidatedForBilling())) {
            throw new DomainValidationException(
                    "La factura solo puede registrarse después de confirmar el pago de todos los tramos.");
        }
        Reservation selected = group.stream().filter(r -> data.reservationId().equals(r.getId()))
                .findFirst().orElseThrow();
        Reservation primary = BookingInvoiceAmount.primaryReservation(group, selected);
        if (primary.isBillingPaymentPartial()) {
            throw new DomainValidationException("La reserva tiene saldo pendiente.");
        }
        if (BookingInvoiceAmount.billableAmount(primary, group).compareTo(data.amount()) != 0) {
            throw new DomainValidationException("El monto a facturar cambió durante la emisión. Volvé a intentar.");
        }
        BookingInvoiceAmount.requireMatchingApproval(data.amount(), group);
        Invoice invoice = invoiceRepository.findByReservationIdForUpdate(data.reservationId())
                .orElseGet(Invoice::new);
        boolean newInvoice = invoice.getId() == null;
        if (newInvoice) {
            invoice.setReservationId(data.reservationId());
            invoice.setReservation(selected);
        }
        if (invoice.getInvoiceNumber() == null) {
            invoice.setInvoiceNumber(data.invoiceNumber());
        }
        invoice.setPassengerName(data.passengerName());
        invoice.setPassengerCuil(data.passengerCuil());
        invoice.setAmount(data.amount());
        invoice.setPdfUrl(data.pdfUrl());
        invoice.setSentViaWhatsapp(false);
        invoice.setSentAt(null);
        if (newInvoice) {
            entityManager.persist(invoice);
            entityManager.flush();
        }
        group.forEach(r -> r.setInvoiceIssued(true));
        return invoice;
    }

    @Transactional
    public void updateBillingAmount(UUID reservationId, BigDecimal amount, boolean partial) {
        if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 2
                || amount.compareTo(new BigDecimal("1000000000000")) >= 0) {
            throw new DomainValidationException("Ingresá un monto positivo con hasta 12 enteros y 2 decimales.");
        }
        var group = lockBillingGroup(reservationId);
        var selected = group.stream().filter(r -> reservationId.equals(r.getId())).findFirst()
                .orElseThrow(() -> new AgendaTripNotFoundException(reservationId));
        var active = group.stream().filter(ReservationUpdateCapacityService::active).toList();
        var primary = BookingInvoiceAmount.primaryReservation(active, selected);
        if (!ReservationUpdateCapacityService.active(primary)) {
            throw new DomainValidationException("No se puede editar el monto de una reserva cancelada.");
        }
        if (group.stream().anyMatch(Reservation::isInvoiceIssued)
                || invoiceRepository.existsByReservationIdIn(group.stream().map(Reservation::getId).toList())) {
            throw new DomainValidationException("La reserva ya tiene una factura registrada.");
        }
        if (BookingInvoiceAmount.total(active).signum() <= 0) {
            throw new DomainValidationException("No se emiten facturas fiscales para reservas bonificadas al 100%.");
        }
        if (!partial && active.stream().allMatch(Reservation::isPaymentValidatedForBilling)) {
            BookingInvoiceAmount.requireMatchingApproval(amount, active);
        }
        primary.setBillingAmount(amount);
        primary.setBillingPaymentPartial(partial);
    }

    private List<Reservation> lockBillingGroup(UUID reservationId) {
        String groupCode = reservations.findBillingGroupCodeById(reservationId).orElse(null);
        var group = groupCode == null
                ? List.of(reservations.findByIdForUpdate(reservationId)
                        .orElseThrow(() -> new AgendaTripNotFoundException(reservationId)))
                : reservations.findReservationGroupForUpdate(groupCode);
        if (group.isEmpty()) {
            group = List.of(reservations.findByIdForUpdate(reservationId)
                    .orElseThrow(() -> new AgendaTripNotFoundException(reservationId)));
        }
        // Si el SELECT esperó a la ida, su snapshot puede haber omitido un regreso recién agregado.
        String currentCode = reservations.findBillingGroupCodeById(reservationId).orElse(null);
        if (currentCode != null) {
            var currentGroup = reservations.findReservationGroupForUpdate(currentCode);
            if (!currentGroup.isEmpty()) group = currentGroup;
        }
        // OpenEntityManagerInView puede haber cargado las reservas antes del bloqueo.
        // Refrescar con las filas ya bloqueadas evita facturar un estado de pago anterior.
        group.forEach(entityManager::refresh);
        return group;
    }

    @Transactional
    public Invoice updateDeliveryStatus(UUID invoiceId, boolean sent, LocalDateTime sentAt) {
        Invoice invoice = invoiceRepository.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> new IllegalStateException(
                        "La factura desapareció durante la emisión: " + invoiceId));
        invoice.setSentViaWhatsapp(sent);
        invoice.setSentAt(sent ? sentAt : null);
        return invoice;
    }

    public record InvoiceData(
            UUID reservationId,
            String invoiceNumber,
            String passengerName,
            String passengerCuil,
            BigDecimal amount,
            String pdfUrl) {
    }
}
