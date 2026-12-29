package com.lunaris.ansenuza.application.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.model.ManualBookingOperation;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.ManualReservationOptions;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ManualBookingOperations {
    private final EntityManager em;
    private final ReservationRepository reservations;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    private ManualBookingOperation find(UUID draftId) {
        return em.createQuery("select o from ManualBookingOperation o where o.draftId = :id",
                ManualBookingOperation.class).setParameter("id", draftId).getResultStream().findFirst().orElse(null);
    }

    List<UUID> openDrafts(String phone) {
        return em.createQuery("""
                select o.draftId from ManualBookingOperation o
                where o.sourcePhone = :phone and o.content is not null and o.resultId is null
                order by o.draftId
                """, UUID.class).setParameter("phone", phone).getResultList();
    }

    String read(String phone, UUID draftId) {
        var op = find(draftId);
        if (op == null || !phone.equals(op.getSourcePhone()) || op.getContent() == null) {
            throw new DomainValidationException("El borrador no existe o ya se confirmó.");
        }
        return op.getContent();
    }

    // El bloqueo dura hasta el commit, incluso cuando todavía no hay fila que bloquear.
    ManualBookingOperation claim(ManualReservationOptions options) {
        UUID key = options.getIdempotencyKey();
        em.unwrap(org.hibernate.Session.class).doWork(connection -> {
            if ("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
                try (var statement = connection.prepareStatement("select pg_advisory_xact_lock(?)")) {
                    statement.setLong(1, key.getMostSignificantBits() ^ key.getLeastSignificantBits());
                    statement.execute();
                }
            }
        });
        String identity = options.getOperation() + "/" + options.getReservationId() + "/" + options.getBookingGroupCode();
        var op = find(options.getDraftId());
        if (op == null) {
            if (!em.createQuery("select o.id from ManualBookingOperation o where o.idempotencyKey = :key", UUID.class)
                    .setParameter("key", key).getResultList().isEmpty()) {
                throw new DomainValidationException("La clave pertenece a otro borrador.");
            }
            op = new ManualBookingOperation();
            op.setDraftId(options.getDraftId());
            op.setIdempotencyKey(key);
            op.setOperationIdentity(identity);
            em.persist(op);
        } else if (!key.equals(op.getIdempotencyKey()) || !identity.equals(op.getOperationIdentity())) {
            throw new DomainValidationException("La identidad del borrador cambió.");
        }
        return op;
    }

    void saveDraft(String phone, ManualReservationOptions form, String content) {
        var op = claim(form);
        if (op.getResultId() != null || op.getSourcePhone() != null && !phone.equals(op.getSourcePhone())) {
            throw new DomainValidationException("El borrador ya se confirmó o pertenece a otro chat.");
        }
        op.setSourcePhone(phone);
        op.setContent(content);
    }

    com.lunaris.ansenuza.domain.model.Passenger editOwner(Reservation input, String phone) {
        var selected = reservations.findById(input.getId()).orElseThrow(
                () -> new DomainValidationException("La reserva no existe."));
        var owner = selected.getPassenger();
        if (!input.getBookingGroupCode().equals(BookingInvoiceAmount.groupCode(selected))
                || owner == null || !phone.equals(com.lunaris.ansenuza.shared.PhoneUtils
                        .normalizeArgentinePhone(owner.getPhone()))) {
            throw new DomainValidationException("El pasajero o el grupo no corresponde a la reserva.");
        }
        return owner;
    }

    String fingerprint(Reservation r, String schedule, ManualReservationOptions options) {
        var p = r.getPassenger();
        try {
            byte[] bytes = json.writeValueAsBytes(new Object[] {options, schedule, p.getPhone(),
                    p.getFirstName(), p.getLastName(), p.getCuil(), r.getTravelDate(), r.getReturnDate(),
                    r.getPickupLocality(), r.getDestination(), r.getPickupAddress(), r.getPassengerCount(),
                    r.getDepartureSchedule(), r.getRoundTrip(), r.getRequiresInvoice(), r.getNotes()});
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("No se pudo identificar la solicitud.", e);
        }
    }

    List<Reservation> replay(ManualBookingOperation op, String hash) {
        if (!hash.equals(op.getRequestHash())) {
            throw new DomainValidationException("La operación ya fue confirmada con otros datos.");
        }
        var saved = reservations.findById(op.getResultId()).orElseThrow(
                () -> new DomainValidationException("La reserva original ya no existe."));
        var group = reservations.findReservationGroup(BookingInvoiceAmount.groupCode(saved));
        return group.isEmpty() ? List.of(saved) : group;
    }
}
