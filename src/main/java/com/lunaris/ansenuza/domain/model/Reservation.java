package com.lunaris.ansenuza.domain.model;

import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "reservations")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder(toBuilder = true)
public class Reservation {

    private static final LocalDate OPEN_RETURN_SENTINEL_DATE = LocalDate.of(2099, 12, 31);

    public enum TravelStatus {
        SCHEDULED,
        PENDING,
        REALIZED,
        OPEN_RETURN,
        PARTIALLY_COMPLETED,
        COMPLETED,
        CANCELED,
        NO_SHOW,
        CONFIRMED,
        ROUTE_SENT,
        IN_PROGRESS,
        ONBOARD,
        BOARDED,
        ONBOARDED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "passenger_id", nullable = false)
    private Passenger passenger;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "driver_id")
    private Driver driver;

    // 🛠️ CORRECCIÓN CRÍTICA: Se cambia a nullable = true para sincronizar con la migración V31 de Flyway
    // Evita que Hibernate lance una excepción en Render al procesar flujos o vueltas diferidas
    @Column(name = "travel_date", nullable = true)
    private LocalDate travelDate;

    @Column(name = "pickup_locality", nullable = false)
    private String pickupLocality;

    @Column(name = "pickup_address", nullable = true)
    private String pickupAddress;

    @Column(name = "destination", nullable = false)
    private String destination;

    @Column(name = "amount")
    private BigDecimal amount;

    /** Pago externo ya reconocido cuando una edición deja una diferencia pendiente. */
    @Column(name = "recognized_paid_amount", precision = 10, scale = 2)
    private BigDecimal recognizedPaidAmount;

    public BigDecimal recognizedPayment() {
        if (hasVerifiedPayment()) {
            return (amount == null ? BigDecimal.ZERO : amount)
                    .add(extraAmount == null ? BigDecimal.ZERO : extraAmount);
        }
        return recognizedPaidAmount == null ? BigDecimal.ZERO : recognizedPaidAmount;
    }

    public BigDecimal pendingPayment() {
        return (amount == null ? BigDecimal.ZERO : amount)
                .add(extraAmount == null ? BigDecimal.ZERO : extraAmount)
                .subtract(recognizedPayment()).max(BigDecimal.ZERO);
    }

    /** Importe externo de un tramo. Si el precio es grupal, requiere distribuirse entre los tramos. */
    public BigDecimal recognizedPaymentForRefund() {
        return approvedPaymentAmount != null && hasVerifiedPayment()
                ? approvedPaymentAmount : recognizedPayment();
    }

    public boolean hasVerifiedPayment() {
        return Boolean.TRUE.equals(paymentVerified) || paymentStatus == PaymentStatus.PAID;
    }

    /** true únicamente cuando amount contiene el total del grupo repetido en cada tramo. */
    @Column(name = "amount_is_group_total", nullable = false)
    private boolean amountIsGroupTotal;

    /** Saldo histórico debitado al crear esta reserva; forma parte del valor pagado. */
    @Builder.Default
    @Column(name = "used_balance", nullable = false)
    private BigDecimal usedBalance = BigDecimal.ZERO;

    @Column(name = "round_trip")
    private Boolean roundTrip;

    @Enumerated(EnumType.STRING)
    @Column(name = "trip_type", length = 50)
    private TripType tripType;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "trip_category", nullable = false, length = 16)
    private TripCategory tripCategory = TripCategory.REGULAR;

    @Column(name = "origin_custom", length = 100)
    private String originCustom;

    @Column(name = "destination_custom", length = 100)
    private String destinationCustom;

    /** Precio acordado: por persona salvo que customPriceIsTotal sea true. */
    @Column(name = "custom_price", precision = 10, scale = 2)
    private BigDecimal customPrice;

    @Column(name = "custom_price_is_total", nullable = false)
    private boolean customPriceIsTotal;

    @Column(name = "special_whatsapp_allowed", nullable = false)
    @Builder.Default
    private boolean specialWhatsappAllowed = true;

    public boolean permitsTripWhatsApp() {
        return !isSpecialTrip() || specialWhatsappAllowed;
    }

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "payment_status", nullable = false, length = 16)
    private PaymentStatus paymentStatus = PaymentStatus.PENDING;

    @Column(name = "invoice_issued", nullable = false)
    private boolean invoiceIssued;

    @Column(name = "approved_payment_amount", precision = 19, scale = 2)
    private BigDecimal approvedPaymentAmount;

    @Column(name = "billing_amount", precision = 14, scale = 2)
    private BigDecimal billingAmount;

    @Column(name = "billing_payment_partial", nullable = false)
    private boolean billingPaymentPartial;

    @Column(name = "return_date")
    private LocalDate returnDate;

    @Column(name = "is_flexible_return_time", nullable = false)
    private boolean flexibleReturnTime;

    @Column(name = "return_time_preference", length = 500)
    private String returnTimePreference;

    /** La fecha de regreso es estimada mientras el horario siga pendiente. */
    public void validateFlexibleReturn() {
        if (!flexibleReturnTime) return;
        if (!Boolean.TRUE.equals(roundTrip) || tripType != TripType.OPEN_RETURN) {
            throw new DomainValidationException("El horario flexible requiere una vuelta abierta.");
        }
        if (returnDate == null && (returnTimePreference == null || returnTimePreference.isBlank())) {
            throw new DomainValidationException("Indicá una fecha estimada o una preferencia para la vuelta flexible.");
        }
        if (returnDate != null && travelDate != null && returnDate.isBefore(travelDate)) {
            throw new DomainValidationException("El regreso no puede ser anterior a la ida.");
        }
        if (returnTimePreference != null) {
            returnTimePreference = returnTimePreference.trim();
            if (returnTimePreference.length() > 500) {
                throw new DomainValidationException("La preferencia de regreso admite hasta 500 caracteres.");
            }
        }
    }

    @Column(name = "extra_amount")
    private BigDecimal extraAmount;

    @Column(name = "promotion_code", length = 4)
    private String promotionCode;

    @Column(name = "promotion_id")
    private UUID promotionId;

    @ManyToOne
    @JoinColumn(name = "promotion_id", insertable = false, updatable = false)
    private Promotion promotion;

    @Column(name = "promotion_discount_percentage")
    private Integer promotionDiscountPercentage;

    @Builder.Default
    @Column(name = "discount_amount", nullable = false)
    private BigDecimal discountAmount = BigDecimal.ZERO;

    @Column(name = "payment_verified", nullable = false)
    private Boolean paymentVerified;

    @Convert(converter = com.lunaris.ansenuza.domain.model.converter.ReservationStatusConverter.class)
    @Column(name = "status") // Flujo canónico: PENDING_PAYMENT, PAYMENT_RECEIVED, CONFIRMED, CANCELLED
    private String status; 

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "source", nullable = false, length = 20)
    private ReservationSource source = ReservationSource.MANUAL;

    @Builder.Default
    @Convert(converter = com.lunaris.ansenuza.domain.model.converter.TravelStatusConverter.class)
    @Column(name = "travel_status", nullable = false, length = 20)
    private TravelStatus travelStatus = TravelStatus.PENDING;

    @Column(name = "notes", length = 500)
    private String notes;

    @Column(name = "manual_notification_attempt_at")
    private LocalDateTime manualNotificationAttemptAt;

    @Column(name = "invoice_url", length = 2048)
    private String invoiceUrl;

    @Column(name = "manual_notification_pending", nullable = false)
    private boolean manualNotificationPending;

    @Column(name = "manual_notification_waiting_reply", nullable = false)
    private boolean manualNotificationWaitingReply;

    @Column(name = "manual_confirmation_sent_at")
    private LocalDateTime manualConfirmationSentAt;

    @Column(name = "manual_invoice_delivered_url", columnDefinition = "text")
    private String manualInvoiceDeliveredUrl;

    @Column(name = "payment_receipt_url", length = 500)
    private String paymentReceiptUrl;

    @Column(name = "payment_expires_at")
    private LocalDateTime paymentExpiresAt;

    @Column(name = "waiting_list_entry_id")
    private Long waitingListEntryId;

    // 💰 Momento exacto en que se confirmó el pago (para el registro de ingresos diario/mensual)
    @Column(name = "payment_confirmed_at")
    private LocalDateTime paymentConfirmedAt;

    @Column(name = "companion_names", length = 500)
    private String companionNames;

    @Column(name = "passenger_count")
    private Integer passengerCount;

    @Builder.Default
    @Column(name = "returned_passenger_count", nullable = false)
    private Integer returnedPassengerCount = 0;

    @Column(name = "reservation_code", unique = true, length = 20)
    private String reservationCode;

    @Column(name = "booking_group_code", length = 64)
    private String bookingGroupCode;

    @Column(name = "route_direction", length = 16)
    private String routeDirection;

    @Column(name = "return_audit_sent_at")
    private LocalDateTime returnAuditSentAt;

    // 🕒 TIMESTAMPS DE AUDITORÍA EMPRESARIAL (Nativos de Hibernate)
    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    // 🕒 Campo de horario de salida (unificado con el bot y la agenda)
    @Column(name = "departure_schedule")
    private String departureSchedule;

    @Column(name = "route_sequence")
    private Integer routeSequence;

    @Builder.Default
    @Column(name = "requires_invoice", nullable = false)
    private Boolean requiresInvoice = true; // Valor legado; se respeta la selección explícita del operador.

    @PrePersist
    @PreUpdate
    void prePersist() {
        if (tripCategory == null) tripCategory = TripCategory.REGULAR;
        synchronizePaymentAndBilling();
        if (isSpecialTrip() && invoiceIssued && paymentStatus != PaymentStatus.PAID) {
            throw new DomainValidationException(
                    "No se puede emitir una factura de un viaje especial con pago pendiente.");
        }
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (createdAt == null) {
            createdAt = com.lunaris.ansenuza.shared.ArgentinaTime.now();
        }
        if (paymentExpiresAt == null && !Boolean.TRUE.equals(paymentVerified)
                && ("PENDING_PAYMENT".equalsIgnoreCase(status)
                    || "PENDING_VERIFICATION".equalsIgnoreCase(status))) {
            paymentExpiresAt = createdAt.plusMinutes(20);
        }
        if (travelStatus == null) {
            travelStatus = TravelStatus.PENDING;
        }
        if (source == null) {
            source = ReservationSource.MANUAL;
        }
        if (requiresInvoice == null) requiresInvoice = true;
        if (returnedPassengerCount == null || returnedPassengerCount < 0) {
            returnedPassengerCount = 0;
        }
        if (tripType == null) {
            tripType = Boolean.TRUE.equals(roundTrip)
                    ? (returnDate == null ? TripType.OPEN_RETURN : TripType.ROUND_TRIP)
                    : TripType.ONE_WAY;
        }
        if ((routeDirection == null || routeDirection.isBlank())
                && pickupLocality != null && destination != null) {
            boolean fromCordoba = pickupLocality.toLowerCase(java.util.Locale.ROOT)
                    .replace("ó", "o").contains("cordoba");
            boolean toCordoba = destination.toLowerCase(java.util.Locale.ROOT)
                    .replace("ó", "o").contains("cordoba");
            routeDirection = fromCordoba && !toCordoba ? "VUELTA"
                    : !fromCordoba && toCordoba ? "IDA" : routeDirection;
        }
        if ("CANCELLED".equalsIgnoreCase(status)) {
            routeSequence = null;
        }
    }

    public int getTotalSeats() {
        if (this.passengerCount == null || this.passengerCount < 1) {
            return 1;
        }
        return this.passengerCount;
    }

    public boolean isSpecialTrip() {
        return tripCategory == TripCategory.SPECIAL;
    }

    /** Validación de dominio compartida por API y formulario, antes de escribir pasajeros. */
    public void prepareSpecialTripCreation() {
        if (!isSpecialTrip()) return;
        originCustom = requiredCustomLocation(originCustom, "origen");
        destinationCustom = requiredCustomLocation(destinationCustom, "destino");
        if (passengerCount == null || passengerCount < 1 || passengerCount > 9) {
            throw new DomainValidationException(
                    "El viaje especial admite de 1 a 9 pasajeros (titular y hasta 8 acompañantes).");
        }
        if (customPrice == null || customPrice.signum() <= 0
                || customPrice.compareTo(new BigDecimal("99999999.99")) > 0
                || customPrice.stripTrailingZeros().scale() > 2) {
            throw new DomainValidationException(
                    "El precio personalizado debe ser positivo, con hasta ocho enteros y dos decimales.");
        }
        if (invoiceIssued || invoiceUrl != null) {
            throw new DomainValidationException("La factura se registra después del alta del viaje.");
        }
        if (departureSchedule == null || !departureSchedule.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) {
            throw new DomainValidationException(
                    "El horario del viaje especial debe tener formato HH:mm.");
        }
        pickupLocality = originCustom;
        destination = destinationCustom;
        amount = customPriceIsTotal ? customPrice : customPrice.multiply(BigDecimal.valueOf(passengerCount));
        // El servicio distribuye el total acordado entre tramos.
        extraAmount = BigDecimal.ZERO;
        discountAmount = BigDecimal.ZERO;
        amountIsGroupTotal = false;
        synchronizePaymentAndBilling();
        paymentExpiresAt = null;
    }

    /** Invariante común para todos los caminos de alta y verificación de pago. */
    public void synchronizePaymentAndBilling() {
        boolean paid = Boolean.TRUE.equals(paymentVerified) || paymentStatus == PaymentStatus.PAID;
        paymentStatus = paid ? PaymentStatus.PAID : PaymentStatus.PENDING;
        paymentVerified = paid;
        if (paid) {
            status = "CANCELLED".equalsIgnoreCase(status) || "CANCELED".equalsIgnoreCase(status)
                    || "REJECTED".equalsIgnoreCase(status) || "EXPIRED".equalsIgnoreCase(status)
                    || "COMPLETED".equalsIgnoreCase(status) ? status : "CONFIRMED";
            if (paymentConfirmedAt == null) paymentConfirmedAt = com.lunaris.ansenuza.shared.ArgentinaTime.now();
            paymentExpiresAt = null;
        }
        if (paid || "CONFIRMED".equalsIgnoreCase(status) || hasPaymentReceipt()) requiresInvoice = true;
    }

    public boolean isPaymentValidatedForBilling() {
        return Boolean.TRUE.equals(paymentVerified) && !java.util.Set.of("CANCELLED", "CANCELED", "EXPIRED", "REJECTED")
                .contains(status == null ? "" : status.toUpperCase(java.util.Locale.ROOT));
    }

    public boolean hasPaymentReceipt() {
        return paymentReceiptUrl != null && !paymentReceiptUrl.isBlank() && !"null".equalsIgnoreCase(paymentReceiptUrl.trim());
    }

    private static String requiredCustomLocation(String location, String label) {
        if (location == null || location.isBlank() || location.trim().length() > 100) {
            throw new DomainValidationException(
                    "El " + label + " personalizado es obligatorio y admite hasta 100 caracteres.");
        }
        return location.trim();
    }

    public boolean isScheduledConfirmedTrip() {
        if (travelDate == null || OPEN_RETURN_SENTINEL_DATE.equals(travelDate)
                || !"CONFIRMED".equalsIgnoreCase(status)
                || travelStatus == TravelStatus.OPEN_RETURN) {
            return false;
        }
        boolean returnLeg = reservationCode != null && reservationCode.endsWith("-VUELTA");
        return !returnLeg || returnDate != null && !OPEN_RETURN_SENTINEL_DATE.equals(returnDate);
    }

    public void setReservationCode(String reservationCode) {
        this.reservationCode = reservationCode;
    }

    public void setScheduleBlock(String departureSchedule) {
      // TODO Auto-generated method stub
      throw new UnsupportedOperationException("Unimplemented method 'setScheduleBlock'");
    }


    
}
