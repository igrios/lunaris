package com.lunaris.ansenuza.application.usecase;

import com.lunaris.ansenuza.application.port.MessagingPort;
import com.lunaris.ansenuza.application.port.PassengerContactTemplate;
import com.lunaris.ansenuza.domain.model.ManualReservationCreated;
import com.lunaris.ansenuza.domain.model.PassengerMessageReceived;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.service.WhatsAppConversationWindowService;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.shared.PhoneUtils;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Slf4j
public class ManualReservationNotificationService {
    public static final String PROMO = "Recordá que la próxima vez podés gestionar tus viajes directamente desde este número a través de nuestro bot.";
    private final ReservationRepository reservations;
    private final WhatsAppConversationWindowService window;
    private final MessagingPort messaging;
    private final com.lunaris.ansenuza.domain.repository.InvoiceRepository invoices;
    private final TransactionTemplate transaction;
    private final TransactionTemplate withoutTransaction;

    public ManualReservationNotificationService(ReservationRepository reservations,
            WhatsAppConversationWindowService window, MessagingPort messaging,
            PlatformTransactionManager manager,
            com.lunaris.ansenuza.domain.repository.InvoiceRepository invoices) {
        this.reservations = reservations;
        this.window = window;
        this.messaging = messaging;
        this.invoices = invoices;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        withoutTransaction = new TransactionTemplate(manager);
        withoutTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void created(ManualReservationCreated event) {
        deliver(event.reservationId(), false);
    }

    @EventListener
    public void incoming(PassengerMessageReceived event) {
        String phone;
        try {
            phone = PhoneUtils.normalizeArgentinePhone(event.phone());
        } catch (com.lunaris.ansenuza.domain.exception.DomainValidationException invalidPhone) {
            return;
        }
        try {
            for (Reservation reservation : reservations.findByPassengerPhoneAndManualNotificationWaitingReplyTrue(phone)) {
                deliver(reservation.getId(), true);
            }
        } catch (RuntimeException exception) {
            log.error("No se pudo recuperar el detalle pendiente del pasajero", exception);
        }
    }

    @Scheduled(fixedDelayString = "${lunaris.manual-notification.retry-ms:60000}")
    public void retryPending() {
        var now = com.lunaris.ansenuza.shared.ArgentinaTime.now();
        reservations.findRetryableManualNotifications(now.minusMinutes(5), now.minusHours(24),
                org.springframework.data.domain.PageRequest.of(0, 50))
                .forEach(reservation -> deliver(reservation.getId(), reservation.isManualNotificationWaitingReply()));
    }

    /** Asociar la factura nunca reemplaza la evidencia de pago del pasajero. */
    public boolean invoiceReady(UUID id, String url) {
        return invoiceReady(id, url, false);
    }

    public boolean invoiceReady(UUID id, String url, boolean resend) {
        UUID anchor = transaction.execute(status -> {
            Reservation reservation = reservations.findById(id).orElseThrow();
            String groupCode = com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount.groupCode(reservation);
            var group = groupCode.startsWith("UUID:") ? reservations.findAllByIdForUpdate(List.of(id))
                    : reservations.findReservationGroupForUpdate(groupCode);
            if (group.isEmpty()) group = List.of(reservation);
            var target = group.stream().filter(r -> r.isManualNotificationPending()
                    || r.isManualNotificationWaitingReply() || r.getManualConfirmationSentAt() != null)
                    .findFirst().orElse(group.getFirst());
            for (Reservation leg : group) {
                leg.setInvoiceUrl(url);
                if (!leg.getId().equals(target.getId())) {
                    leg.setManualNotificationPending(false);
                    leg.setManualNotificationWaitingReply(false);
                }
            }
            if (!target.permitsTripWhatsApp()) return target.getId();
            if (resend) target.setManualInvoiceDeliveredUrl(null);
            if (!url.equals(target.getManualInvoiceDeliveredUrl())) target.setManualNotificationPending(true);
            return target.getId();
        });
        deliver(anchor, false);
        return Boolean.TRUE.equals(transaction.execute(status -> reservations.findById(anchor)
                .map(r -> url.equals(r.getManualInvoiceDeliveredUrl())).orElse(false)));
    }

    public void deliver(UUID id, boolean replying) {
        try {
            Reservation reservation = transaction.execute(status -> {
                var locked = reservations.findAllByIdForUpdate(List.of(id));
                if (locked.isEmpty()) return null;
                Reservation r = locked.getFirst();
                if (!r.permitsTripWhatsApp() || !r.isManualNotificationPending()) return null;
                if (r.isManualNotificationWaitingReply() && !replying) return null;
                var now = com.lunaris.ansenuza.shared.ArgentinaTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
                if (r.getManualNotificationAttemptAt() != null
                        && r.getManualNotificationAttemptAt().isAfter(now.minusMinutes(5))) return null;
                if (java.util.Set.of("CANCELLED", "CANCELED", "EXPIRED", "REJECTED").contains(value(r.getStatus()))) {
                    r.setManualNotificationPending(false);
                    r.setManualNotificationWaitingReply(false);
                    return null;
                }
                r.setManualNotificationAttemptAt(now);
                if (replying) r.setManualNotificationWaitingReply(false);
                return r;
            });
            if (reservation == null) return;
            withoutTransaction.executeWithoutResult(status -> dispatch(reservation, replying));
        } catch (RuntimeException exception) {
            log.error("La notificación de la reserva {} continúa pendiente", id, exception);
        }
    }

    private void dispatch(Reservation reservation, boolean replying) {
        String phone = reservation.getPassenger().getPhone();
        boolean active = replying || window.isActive(phone);
        List<String> parameters = parameters(reservation);
        if (!active) {
            messaging.sendTemplate(phone, PassengerContactTemplate.NAME,
                    PassengerContactTemplate.parameters(reservation.getPassenger().getFirstName()),
                    sent -> complete(reservation, sent, true));
            return;
        }
        if (reservation.getManualConfirmationSentAt() != null) {
            sendInvoiceOrComplete(reservation);
            return;
        }
        messaging.sendText(phone, confirmation(parameters) + extendedDetails(reservation), sent -> {
            if (!sent) {
                complete(reservation, false, false);
                return;
            }
            var confirmedAt = com.lunaris.ansenuza.shared.ArgentinaTime.now();
            transaction.executeWithoutResult(status -> reservations.findById(reservation.getId())
                    .ifPresent(r -> r.setManualConfirmationSentAt(confirmedAt)));
            reservation.setManualConfirmationSentAt(confirmedAt);
            sendInvoiceOrComplete(reservation);
        });
    }

    private record InvoiceDelivery(String url, boolean paid, String deliveredUrl) {}

    private void sendInvoiceOrComplete(Reservation reservation) {
        var current = transaction.execute(status -> reservations.findById(reservation.getId())
                .filter(Reservation::permitsTripWhatsApp)
                .map(r -> new InvoiceDelivery(r.getInvoiceUrl(), r.isPaymentValidatedForBilling(), r.getManualInvoiceDeliveredUrl()))
                .orElse(null));
        if (current == null) return;
        reservation.setInvoiceUrl(current.url());
        reservation.setPaymentVerified(current.paid());
        reservation.setManualInvoiceDeliveredUrl(current.deliveredUrl());
        if (reservation.getInvoiceUrl() == null || !Boolean.TRUE.equals(reservation.getPaymentVerified())
                || reservation.getInvoiceUrl().equals(reservation.getManualInvoiceDeliveredUrl())) {
            complete(reservation, true, false);
            return;
        }
        messaging.sendDocumentUrl(reservation.getPassenger().getPhone(), reservation.getInvoiceUrl(), "Factura.pdf",
                "Factura de tu reserva " + reservation.getReservationCode(), sent -> {
                    if (sent) {
                        transaction.executeWithoutResult(status -> reservations.findById(reservation.getId())
                                .ifPresent(r -> r.setManualInvoiceDeliveredUrl(reservation.getInvoiceUrl())));
                        reservation.setManualInvoiceDeliveredUrl(reservation.getInvoiceUrl());
                    }
                    complete(reservation, sent, false);
                });
    }

    private void complete(Reservation attempt, boolean sent, boolean hsm) {
        Boolean sendQueuedInvoice = transaction.execute(status -> {
            var locked = reservations.findAllByIdForUpdate(List.of(attempt.getId()));
            if (locked.isEmpty()) return false;
            Reservation reservation = locked.getFirst();
            if (!java.util.Objects.equals(reservation.getManualNotificationAttemptAt(), attempt.getManualNotificationAttemptAt())) return false;
            reservation.setManualNotificationAttemptAt(null);
            boolean queuedInvoice = reservation.getInvoiceUrl() != null && reservation.isPaymentValidatedForBilling()
                    && !reservation.getInvoiceUrl().equals(reservation.getManualInvoiceDeliveredUrl());
            reservation.setManualNotificationPending(!sent || hsm || queuedInvoice);
            reservation.setManualNotificationWaitingReply(sent && hsm);
            if (sent && !hsm && reservation.getInvoiceUrl() != null
                    && reservation.getInvoiceUrl().equals(reservation.getManualInvoiceDeliveredUrl())) {
                String code = com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount.groupCode(reservation);
                var group = code.startsWith("UUID:") ? List.of(reservation) : reservations.findReservationGroup(code);
                var ids = group.isEmpty() ? List.of(reservation.getId()) : group.stream().map(Reservation::getId).toList();
                invoices.findFirstByReservationIdIn(ids).ifPresent(invoice -> {
                    invoice.setSentViaWhatsapp(true);
                    invoice.setSentAt(com.lunaris.ansenuza.shared.ArgentinaTime.now());
                });
            }
            return sent && !hsm && queuedInvoice;
        });
        if (Boolean.TRUE.equals(sendQueuedInvoice)) deliver(attempt.getId(), true);
    }

    public static List<String> parameters(Reservation reservation) {
        String document = reservation.getInvoiceUrl();
        if (document == null || document.isBlank()) document = reservation.getPaymentReceiptUrl();
        if (document == null || document.isBlank()) document = Boolean.TRUE.equals(reservation.getRequiresInvoice()) ? "Factura pendiente de emisión y envío por administración" : "No solicitado";
        return List.of(reservation.getPassenger().getFirstName(), reservation.getPickupLocality(),
                reservation.getDestination(), String.valueOf(reservation.getTravelDate()) + " " + value(reservation.getDepartureSchedule()),
                reservation.getReservationCode(), document).stream()
                .map(parameter -> parameter.replaceAll("\\s+", " ").trim()).toList();
    }

    public static String confirmation(List<String> p) {
        return "¡Hola %s! Tu viaje fue registrado por la administración 🚌✨\n\n📍 Trayecto: %s -> %s\n📅 Fecha y hora: %s\n🎟️ Código de reserva: %s\n📄 Factura/Comprobante: %s\n\n%s"
                .formatted(p.get(0), p.get(1), p.get(2), p.get(3), p.get(4), p.get(5), PROMO);
    }

    private static String extendedDetails(Reservation r) {
        return "\n\nDomicilio: " + value(r.getPickupAddress()) + "\nPasajeros: " + r.getPassengerCount()
                + "\nAcompañantes: " + value(r.getCompanionNames()) + "\nTipo de viaje: " + tripLabel(r)
                + (r.isSpecialTrip() ? (r.isCustomPriceIsTotal() ? "\nViaje especial — Precio total acordado: $"
                        : "\nViaje especial — Precio por persona: $") + r.getCustomPrice()
                        : "")
                + "\nPago: " + (Boolean.TRUE.equals(r.getPaymentVerified()) ? "Pagado" : "Pendiente")
                + (Boolean.TRUE.equals(r.getPaymentVerified()) ? "" : "\nLa factura se habilita después de registrar el pago.")
                + pendingDetails(r);
    }

    static String pendingDetails(Reservation reservation) {
        var pending = new java.util.ArrayList<String>();
        String addressRequest = "";
        if (reservation.getPickupAddress() == null || reservation.getPickupAddress().isBlank()) {
            pending.add("la dirección exacta de retiro");
            addressRequest = "\nPor favor, indicanos tu dirección exacta de retiro por este chat (calle, número y localidad).";
        }
        if (reservation.getPassengerCount() != null && reservation.getPassengerCount() > 1
                && (reservation.getCompanionNames() == null || reservation.getCompanionNames().isBlank())) {
            pending.add("los nombres de tus acompañantes");
        }
        if (!Boolean.TRUE.equals(reservation.getPaymentVerified())) pending.add("registrar el pago");
        String context = pending.isEmpty() ? "" : "\n\nNos queda pendiente confirmar: " + String.join(", ", pending) + ".";
        return context + addressRequest + "\nPodés responder libremente por este chat con los detalles o el comprobante de pago. "
                + "Nuestros operadores podrán leer tu mensaje y dejarlo anotado; no necesitás completar un formulario.";
    }

    private static String tripLabel(Reservation reservation) {
        if (reservation.getTripType() == null) return "A confirmar";
        return switch (reservation.getTripType()) {
            case ONE_WAY -> "Solo ida";
            case ROUND_TRIP -> "Ida y vuelta";
            case OPEN_RETURN -> "Ida y vuelta con regreso abierto";
        };
    }

    private static String value(String value) { return value == null || value.isBlank() ? "A confirmar" : value; }
}
