package com.lunaris.ansenuza.domain.model.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import lombok.extern.slf4j.Slf4j;
import com.lunaris.ansenuza.application.usecase.OnboardPassengerUseCase;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.ReservationEvent;
import com.lunaris.ansenuza.domain.model.TripType;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.exception.ReservationAlreadyCompletedException;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationEventRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.domain.repository.CapacityLockRepository;

@Service
@Slf4j
public class ReservationService {

    public record CancellationResult(boolean paymentVerified, BigDecimal creditedAmount) {
        public CancellationResult {
            creditedAmount = creditedAmount == null ? BigDecimal.ZERO : creditedAmount;
        }
    }

    private final ReservationRepository reservationRepository;
    private final ReservationEventRepository reservationEventRepository;
    private final PassengerRepository passengerRepository;
    private final OnboardPassengerUseCase onboardPassengerUseCase;
    private final CapacityLockRepository capacityLockRepository;
    private final PricingAndScheduleService pricingAndScheduleService;

    public ReservationService(ReservationRepository reservationRepository,
            ReservationEventRepository reservationEventRepository,
            PassengerRepository passengerRepository,
            OnboardPassengerUseCase onboardPassengerUseCase) {
        this(reservationRepository, reservationEventRepository, passengerRepository,
                onboardPassengerUseCase, null, null);
    }

    public ReservationService(ReservationRepository reservationRepository,
            ReservationEventRepository reservationEventRepository,
            PassengerRepository passengerRepository,
            OnboardPassengerUseCase onboardPassengerUseCase,
            CapacityLockRepository capacityLockRepository) {
        this(reservationRepository, reservationEventRepository, passengerRepository,
                onboardPassengerUseCase, capacityLockRepository, null);
    }

    public ReservationService(ReservationRepository reservationRepository,
            ReservationEventRepository reservationEventRepository,
            PassengerRepository passengerRepository,
            OnboardPassengerUseCase onboardPassengerUseCase,
            CapacityLockRepository capacityLockRepository,
            PricingAndScheduleService pricingAndScheduleService) {
        this(reservationRepository, reservationEventRepository, passengerRepository,
                onboardPassengerUseCase, capacityLockRepository, pricingAndScheduleService, event -> {});
    }

    private final org.springframework.context.ApplicationEventPublisher notificationEvents;

    @org.springframework.beans.factory.annotation.Autowired
    public ReservationService(ReservationRepository reservationRepository,
            ReservationEventRepository reservationEventRepository, PassengerRepository passengerRepository,
            OnboardPassengerUseCase onboardPassengerUseCase, CapacityLockRepository capacityLockRepository,
            PricingAndScheduleService pricingAndScheduleService,
            org.springframework.context.ApplicationEventPublisher notificationEvents) {
        this.notificationEvents = notificationEvents;
        this.reservationRepository = reservationRepository;
        this.reservationEventRepository = reservationEventRepository;
        this.passengerRepository = passengerRepository;
        this.onboardPassengerUseCase = onboardPassengerUseCase;
        this.capacityLockRepository = capacityLockRepository;
        this.pricingAndScheduleService = pricingAndScheduleService;
    }

    @Transactional
    public List<Reservation> saveManualReservationFlow(Reservation reservation, String returnSchedule) {
        if (reservation.getId() != null) {
            throw new DomainValidationException("La creación manual requiere una reserva nueva.");
        }
        validateManualReservation(reservation);
        resetManualState(reservation);
        reservation.setSource(com.lunaris.ansenuza.domain.model.ReservationSource.MANUAL);
        List<Reservation> saved = saveReservationFlow(reservation, returnSchedule, false);
        for (Reservation leg : saved) {
            if (leg.getTravelStatus() != Reservation.TravelStatus.OPEN_RETURN) {
                leg.setTravelStatus(Reservation.TravelStatus.SCHEDULED);
            }
        }
        saved.getFirst().setManualNotificationPending(saved.getFirst().permitsTripWhatsApp());
        reservationRepository.saveAllAndFlush(saved);
        notificationEvents.publishEvent(new com.lunaris.ansenuza.domain.model.ManualReservationCreated(saved.getFirst().getId()));
        return saved;
    }

    @Transactional
    public List<Reservation> updateManualReservationFlow(Reservation input, String returnSchedule,
            boolean permissionSubmitted) {
        String code = reservationRepository.findBillingGroupCodeById(input.getId()).orElse(null);
        List<Reservation> group = code == null ? List.of(reservationRepository.findByIdForUpdate(input.getId())
                .orElseThrow(() -> new DomainValidationException("Reserva no encontrada.")))
                : reservationRepository.findReservationGroupForUpdate(code);
        if (group.isEmpty()) group = List.of(reservationRepository.findByIdForUpdate(input.getId())
                .orElseThrow(() -> new DomainValidationException("La reserva no existe.")));
        Reservation selected = group.stream().filter(r -> input.getId().equals(r.getId())).findFirst()
                .orElseThrow(() -> new DomainValidationException("La reserva no pertenece al grupo."));
        Reservation primary = BookingInvoiceAmount.primaryReservation(group, selected);
        if (input.getBookingGroupCode() != null
                && (!input.getBookingGroupCode().equals(BookingInvoiceAmount.groupCode(selected))
                    || group.stream().anyMatch(leg -> !leg.getPassenger().getId().equals(input.getPassenger().getId())))) {
            throw new DomainValidationException("La reserva no pertenece al grupo indicado.");
        }
        if (group.size() != (Boolean.TRUE.equals(input.getRoundTrip()) ? 2 : 1)) {
            throw new DomainValidationException("Para sumar un regreso usá «Agregar regreso» en la edición manual. Los tramos existentes se conservan.");
        }
        for (Reservation leg : group) {
            if (leg.getManualNotificationAttemptAt() != null && leg.getManualNotificationAttemptAt()
                    .isAfter(com.lunaris.ansenuza.shared.ArgentinaTime.now().minusMinutes(5))) {
                throw new DomainValidationException("La reserva tiene un aviso en curso. Reintentá la edición en unos segundos.");
            }
            assertNotCompleted(leg);
            assertCancellationAllowed(leg, "ADMIN_PANEL");
            if (leg.isInvoiceIssued() || leg.getInvoiceUrl() != null
                    || List.of("CANCELLED", "CANCELED", "EXPIRED", "REJECTED").contains(leg.getStatus() == null ? "" : leg.getStatus())) {
                throw new DomainValidationException("No se puede modificar un grupo cancelado o ya facturado desde el chat.");
            }
        }
        var before = manualSnapshot(group);
        var beforeNotes = group.stream().map(Reservation::getNotes).toList();
        boolean previouslyAllowed = primary.permitsTripWhatsApp();
        // Validar capacidad sin contar las butacas del grupo que se está editando.
        var excluded = group.stream().map(Reservation::getId).collect(java.util.stream.Collectors.toSet());
        if (!input.isSpecialTrip()) {
            lockAndValidateCapacity(input.getTravelDate(), input.getDepartureSchedule(), input.getPickupLocality(), input.getTotalSeats(), excluded);
            if (group.size() == 2) {
                LocalDate date = input.getReturnDate() == null ? input.getTravelDate() : input.getReturnDate();
                if (input.getReturnDate() == null && !TripRouteCalculatorService.isCordoba(input.getPickupLocality())) {
                    for (String block : List.of("14:00", "17:30")) lockAndValidateCapacity(date, block, input.getDestination(), input.getTotalSeats(), excluded);
                } else lockAndValidateCapacity(date, returnSchedule, input.getDestination(), input.getTotalSeats(), excluded);
            }
        }
        BigDecimal outbound = group.size() == 2 ? input.getAmount().divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP) : input.getAmount();
        BigDecimal discount = group.size() == 2 ? input.getDiscountAmount().divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP) : input.getDiscountAmount();
        boolean partial = group.stream().anyMatch(r -> !r.hasVerifiedPayment()
                && r.recognizedPayment().signum() > 0)
                || group.stream().anyMatch(Reservation::hasVerifiedPayment)
                && group.stream().anyMatch(r -> !r.hasVerifiedPayment());
        if (partial && input.getAmount().add(input.getExtraAmount()).compareTo(BookingInvoiceAmount.total(group)) != 0) {
            throw new DomainValidationException("Para cambiar el precio de un viaje con seña usá el panel de Reservas.");
        }
        boolean paid = group.stream().allMatch(Reservation::hasVerifiedPayment)
                || Boolean.TRUE.equals(input.getPaymentVerified());
        String direction = input.getRouteDirection();
        if (direction == null || direction.isBlank()) direction = routeDirection(input.getPickupLocality(), input.getDestination());
        if (direction == null || direction.isBlank()) direction = "IDA";
        for (Reservation leg : group) {
            boolean reverse = !leg.getId().equals(primary.getId());
            leg.setRouteDirection(reverse ? oppositeDirection(direction) : direction);
            leg.setPassenger(input.getPassenger());
            leg.setTripCategory(input.getTripCategory());
            leg.setOriginCustom(input.isSpecialTrip() ? (reverse ? input.getDestinationCustom() : input.getOriginCustom()) : null);
            leg.setDestinationCustom(input.isSpecialTrip() ? (reverse ? input.getOriginCustom() : input.getDestinationCustom()) : null);
            leg.setCustomPrice(input.isSpecialTrip() ? input.getCustomPrice() : null);
            leg.setCustomPriceIsTotal(input.isSpecialTrip() && input.isCustomPriceIsTotal());
            if (permissionSubmitted) leg.setSpecialWhatsappAllowed(input.isSpecialWhatsappAllowed());
            if (!leg.permitsTripWhatsApp()) {
                leg.setManualNotificationPending(false);
                leg.setManualNotificationWaitingReply(false);
            }
            leg.setPickupLocality(reverse ? input.getDestination() : input.getPickupLocality());
            leg.setDestination(reverse ? input.getPickupLocality() : input.getDestination());
            if (!reverse) leg.setPickupAddress(input.getPickupAddress());
            leg.setTravelDate(reverse ? input.getReturnDate() : input.getTravelDate());
            leg.setReturnDate(input.getReturnDate());
            leg.setRoundTrip(input.getRoundTrip());
            leg.setTripType(Boolean.TRUE.equals(input.getRoundTrip()) ? (input.getReturnDate() == null ? TripType.OPEN_RETURN : TripType.ROUND_TRIP) : TripType.ONE_WAY);
            leg.setDepartureSchedule(reverse ? returnSchedule : input.getDepartureSchedule());
            leg.setPassengerCount(input.getPassengerCount());
            leg.setCompanionNames(input.getCompanionNames());
            if (!partial) {
                leg.setAmount(reverse ? input.getAmount().subtract(outbound) : outbound);
                leg.setAmountIsGroupTotal(false);
                leg.setDiscountAmount(reverse ? input.getDiscountAmount().subtract(discount) : discount);
                leg.setExtraAmount(reverse ? BigDecimal.ZERO : input.getExtraAmount());
            }
            leg.setNotes(input.getNotes());
            leg.setRequiresInvoice(input.getRequiresInvoice());
            if (input.hasPaymentReceipt()) leg.setPaymentReceiptUrl(input.getPaymentReceiptUrl());
            if (!partial) leg.setPaymentVerified(paid);
            leg.setStatus("CONFIRMED");
            leg.synchronizePaymentAndBilling();
            leg.setTravelStatus(reverse && input.getReturnDate() == null ? Reservation.TravelStatus.OPEN_RETURN : Reservation.TravelStatus.SCHEDULED);
        }
        boolean tripChanged = !before.equals(manualSnapshot(group));
        boolean notifyPassenger = primary.permitsTripWhatsApp() && (tripChanged || !previouslyAllowed);
        if (notifyPassenger) {
            primary.setManualNotificationPending(true);
            primary.setManualConfirmationSentAt(null);
        }
        if (tripChanged || !beforeNotes.equals(group.stream().map(Reservation::getNotes).toList())
                || previouslyAllowed != primary.permitsTripWhatsApp()) {
            reservationEventRepository.save(ReservationEvent.builder().reservationId(primary.getId())
                    .eventType("RESERVATION_UPDATED").description("Edición asistida del grupo " + code).triggeredBy("ADMIN_PANEL").build());
            reservationRepository.saveAllAndFlush(group);
            if (notifyPassenger) {
                notificationEvents.publishEvent(new com.lunaris.ansenuza.domain.model.ManualReservationCreated(primary.getId()));
            }
        }
        return group;
    }

    private List<String> manualSnapshot(List<Reservation> group) {
        return group.stream().map(r -> java.util.Arrays.asList(r.getPassenger().getPhone(), r.getPickupLocality(), r.getDestination(), r.getTravelDate(),
                r.getDepartureSchedule(), r.getPickupAddress(), r.getPassengerCount(), r.getCompanionNames(), r.getAmount() == null ? null : r.getAmount().stripTrailingZeros(),
                r.getDiscountAmount() == null ? null : r.getDiscountAmount().stripTrailingZeros(), r.getExtraAmount() == null ? null : r.getExtraAmount().stripTrailingZeros(), r.getTripCategory(), r.getRoundTrip(),
                r.getReturnDate(), r.getPaymentVerified()).toString()).toList();
    }

    public void validateManualReservation(Reservation reservation) {
        reservation.prepareSpecialTripCreation();
        if (reservation.getCompanionNames() != null && reservation.getCompanionNames().length() > 500) {
            throw new DomainValidationException("Los nombres de acompañantes no pueden superar 500 caracteres.");
        }
        if (reservation.getTravelDate() == null || reservation.getPickupLocality() == null
                || reservation.getPickupLocality().isBlank() || reservation.getDestination() == null
                || reservation.getDestination().isBlank()) {
            throw new DomainValidationException("Origen, destino y fecha son obligatorios.");
        }
        if (reservation.getReturnDate() != null && reservation.getReturnDate().isBefore(reservation.getTravelDate())) {
            throw new DomainValidationException("El regreso no puede ser anterior a la ida.");
        }
        if (reservation.getPassengerCount() == null || reservation.getPassengerCount() < 1 || reservation.getPassengerCount() > 9) {
            throw new DomainValidationException("La cantidad de pasajeros debe estar entre 1 y 9.");
        }
        if (reservation.getAmount() == null) {
            reservation.setAmount(pricingAndScheduleService.calculateReservationAmount(
                    reservation.getPickupLocality(), reservation.getDestination(),
                    Boolean.TRUE.equals(reservation.getRoundTrip()), reservation.getPassengerCount()));
        }
        if (reservation.getDiscountAmount() == null) reservation.setDiscountAmount(BigDecimal.ZERO);
        if (reservation.getExtraAmount() == null) reservation.setExtraAmount(BigDecimal.ZERO);
        for (BigDecimal value : List.of(reservation.getAmount(), reservation.getDiscountAmount(), reservation.getExtraAmount())) {
            if (value.signum() < 0 || value.stripTrailingZeros().scale() > 2) {
                throw new DomainValidationException("Los montos deben ser positivos o cero y tener hasta dos decimales.");
            }
        }
        String direction = reservation.getRouteDirection();
        if (direction != null && !direction.isBlank() && !List.of("IDA", "VUELTA").contains(direction)) {
            throw new DomainValidationException("Sentido de viaje inválido.");
        }
    }

    private void resetManualState(Reservation reservation) {
        reservation.setStatus("CONFIRMED");
        reservation.setTravelStatus(Reservation.TravelStatus.SCHEDULED);
        reservation.setPaymentExpiresAt(null);
        reservation.setReturnedPassengerCount(0);
        reservation.setReturnAuditSentAt(null);
        reservation.setRouteSequence(null);
    }

    @Transactional
    public List<Reservation> saveReservationFlow(Reservation mainReservation) {
        return saveReservationFlow(mainReservation, null);
    }

    @Transactional
    public List<Reservation> saveReservationFlow(
            Reservation mainReservation, String returnDepartureSchedule) {
        return saveReservationFlow(mainReservation, returnDepartureSchedule, true);
    }

    private List<Reservation> saveReservationFlow(Reservation mainReservation,
            String returnDepartureSchedule, boolean applyBalance) {
        mainReservation.validateFlexibleReturn();
        if (mainReservation.isFlexibleReturnTime() && returnDepartureSchedule != null
                && !returnDepartureSchedule.isBlank()) {
            throw new DomainValidationException("La vuelta flexible no admite un horario fijo.");
        }
        List<Reservation> savedReservations = new ArrayList<>();

        if (!mainReservation.isSpecialTrip()) lockAndValidateCapacity(mainReservation);
        if (!mainReservation.isSpecialTrip() && !mainReservation.isFlexibleReturnTime()
                && Boolean.TRUE.equals(mainReservation.getRoundTrip())
                && mainReservation.getReturnDate() != null) {
            lockAndValidateCapacity(mainReservation.getReturnDate(), returnDepartureSchedule,
                    mainReservation.getDestination(), mainReservation.getTotalSeats());
        }

        if (!mainReservation.isSpecialTrip() && !mainReservation.isFlexibleReturnTime()
                && Boolean.TRUE.equals(mainReservation.getRoundTrip())
                && (mainReservation.getTripType() == TripType.OPEN_RETURN || mainReservation.getReturnDate() == null)
                && mainReservation.getTravelDate() != null
                && com.lunaris.ansenuza.shared.ArgentinaTime.now().isBefore(mainReservation.getTravelDate().atTime(11, 0))) {
            for (String block : List.of("14:00", "17:30")) {
                lockAndValidateCapacity(mainReservation.getTravelDate(), block,
                        mainReservation.getDestination(), mainReservation.getTotalSeats());
            }
        }

        normalizePassengerName(mainReservation.getPassenger());
        boolean requiresInvoice = Boolean.TRUE.equals(mainReservation.getRequiresInvoice());
        mainReservation.setRequiresInvoice(requiresInvoice);

        // 1. Normalizamos la ruta y sus prefijos para que todos los canales
        // (web, panel y bot) compartan el mismo formato de código.
        String originClean = cleanLocality(mainReservation.getPickupLocality());
        String destClean = cleanLocality(mainReservation.getDestination());
        String outboundDirection = mainReservation.getRouteDirection();
        if (outboundDirection == null || outboundDirection.isBlank()) {
            outboundDirection = routeDirection(originClean, destClean);
        }
        mainReservation.setRouteDirection(outboundDirection);
        String routePrefix = localityPrefix(originClean) + "-" + localityPrefix(destClean);

        // 2. Obtenemos la secuencia estimada para el Nexo de Grupo unificado
        long currentCount = mainReservation.isSpecialTrip() ? 0
                : reservationRepository.countSequenceByRouteAndDate(originClean, destClean, mainReservation.getTravelDate());
        long nextSequence = currentCount + 1;

        // 3. 🛡️ BUCLE DEFENSIVO ANTI-COLISIÓN (Código base de grupo compartido)
        String codigoBase = String.format("%s-%03d", routePrefix, nextSequence);
        if (mainReservation.isSpecialTrip()) {
            codigoBase = newSpecialReservationCode();
        }
        while (reservationRepository.existsByReservationCode(codigoBase)
                || reservationRepository.existsByReservationCode(codigoBase + "-IDA")
                || reservationRepository.existsByReservationCode(codigoBase + "-VUELTA")) {
            nextSequence++;
            codigoBase = mainReservation.isSpecialTrip()
                    ? newSpecialReservationCode()
                    : String.format("%s-%03d", routePrefix, nextSequence);
        }

        // 💳 PASO CRÍTICO DE CUENTA CORRIENTE: Evaluar y aplicar saldo a favor del Pasajero Titular
        Passenger titular = lockPassenger(mainReservation.getPassenger());
        mainReservation.setPassenger(titular);
        BigDecimal saldoDisponible = titular.getCurrentBalance() != null ? titular.getCurrentBalance() : BigDecimal.ZERO;
        BigDecimal costoTotalFlujo = amountWithExtras(mainReservation);
        BigDecimal saldoAplicado = BigDecimal.ZERO;

        if (applyBalance && saldoDisponible.compareTo(BigDecimal.ZERO) > 0
                && costoTotalFlujo.compareTo(BigDecimal.ZERO) > 0) {
            saldoAplicado = saldoDisponible.min(costoTotalFlujo);
            if (saldoDisponible.compareTo(costoTotalFlujo) >= 0) {
                // El saldo cubre todo el viaje
                titular.setCurrentBalance(saldoDisponible.subtract(costoTotalFlujo));
                mainReservation.setAmount(BigDecimal.ZERO);
                mainReservation.setExtraAmount(BigDecimal.ZERO);
                mainReservation.setPaymentVerified(true);
                mainReservation.setStatus("CONFIRMED");
                mainReservation.setPaymentConfirmedAt(
                        com.lunaris.ansenuza.shared.ArgentinaTime.now());
            } else {
                // El saldo cubre una parte del viaje
                BigDecimal saldoRestante = costoTotalFlujo.subtract(saldoDisponible);
                BigDecimal extraAmount = mainReservation.getExtraAmount() == null
                        ? BigDecimal.ZERO : mainReservation.getExtraAmount();
                BigDecimal saldoRestantePositivo = saldoRestante.max(BigDecimal.ZERO);
                BigDecimal extraRestante = extraAmount.min(saldoRestantePositivo);
                mainReservation.setAmount(saldoRestantePositivo.subtract(extraRestante));
                mainReservation.setExtraAmount(extraRestante);
                titular.setCurrentBalance(BigDecimal.ZERO);
            }
            passengerRepository.saveAndFlush(titular);
        }

        // Dividimos el costo equitativamente por tramo usando el enum RoundingMode
        BigDecimal montoIda = Boolean.TRUE.equals(mainReservation.getRoundTrip())
                ? mainReservation.getAmount().divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP)
                : mainReservation.getAmount();
        BigDecimal montoVuelta = Boolean.TRUE.equals(mainReservation.getRoundTrip())
                ? mainReservation.getAmount().subtract(montoIda)
                : BigDecimal.ZERO;
        BigDecimal saldoIda = Boolean.TRUE.equals(mainReservation.getRoundTrip())
                ? saldoAplicado.divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP)
                : saldoAplicado;
        BigDecimal saldoVuelta = Boolean.TRUE.equals(mainReservation.getRoundTrip())
                ? saldoAplicado.subtract(saldoIda)
                : BigDecimal.ZERO;
        BigDecimal descuentoIda = Boolean.TRUE.equals(mainReservation.getRoundTrip())
                ? mainReservation.getDiscountAmount().divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP)
                : mainReservation.getDiscountAmount();
        BigDecimal descuentoVuelta = Boolean.TRUE.equals(mainReservation.getRoundTrip())
                ? mainReservation.getDiscountAmount().subtract(descuentoIda)
                : BigDecimal.ZERO;

        // --- PROCESAMIENTO TRAMO INICIAL ---
        mainReservation.setReservationCode(Boolean.TRUE.equals(mainReservation.getRoundTrip())
                ? codigoBase + "-" + outboundDirection : codigoBase);
        mainReservation.setBookingGroupCode(codigoBase);
        if (mainReservation.getStatus() == null) {
            mainReservation.setStatus(Boolean.TRUE.equals(mainReservation.getPaymentVerified()) ? "CONFIRMED" : "PENDING_PAYMENT");
        }
        if (Boolean.TRUE.equals(mainReservation.getPaymentVerified()) && mainReservation.getPaymentConfirmedAt() == null) {
            mainReservation.setPaymentConfirmedAt(
                    com.lunaris.ansenuza.shared.ArgentinaTime.now());
        }
        
        mainReservation.setAmount(montoIda);
        mainReservation.setUsedBalance(saldoIda);
        mainReservation.setDiscountAmount(descuentoIda);

        Reservation savedMain = reservationRepository.save(mainReservation);
        savedReservations.add(savedMain);

        ReservationEvent eventIda = ReservationEvent.builder()
                .reservationId(savedMain.getId())
                .eventType("RESERVATION_CREATED")
                .description("Tramo de " + outboundDirection
                        + " registrado bajo el grupo " + codigoBase)
                .triggeredBy("API_SYSTEM").build();
        reservationEventRepository.save(eventIda);

        // --- PROCESAMIENTO TRAMO INVERSO ---
        if (Boolean.TRUE.equals(mainReservation.getRoundTrip())) {
            Reservation returnReservation = new Reservation();
            returnReservation.setPassenger(mainReservation.getPassenger());
            returnReservation.setPickupLocality(mainReservation.getDestination()); 
            returnReservation.setDestination(mainReservation.getPickupLocality()); 

            if (mainReservation.getTripType() != TripType.OPEN_RETURN
                    && mainReservation.getReturnDate() != null) {
                returnReservation.setTravelDate(mainReservation.getReturnDate());
                returnReservation.setNotes("Vuelta vinculada al grupo " + codigoBase);
            } else {
                returnReservation.setTravelDate(null);
                returnReservation.setTravelStatus(Reservation.TravelStatus.OPEN_RETURN);
                returnReservation.setNotes("🛑 VUELTA ABIERTA - Pendiente confirmar fecha. Grupo " + codigoBase);
            }

            returnReservation.setFlexibleReturnTime(mainReservation.isFlexibleReturnTime());
            returnReservation.setReturnTimePreference(mainReservation.getReturnTimePreference());
            if (mainReservation.isFlexibleReturnTime()) {
                returnReservation.setReturnDate(mainReservation.getReturnDate());
            }
            returnReservation.setAmount(montoVuelta);
            returnReservation.setUsedBalance(saldoVuelta);
            returnReservation.setDiscountAmount(descuentoVuelta);
            returnReservation.setPromotionCode(mainReservation.getPromotionCode());
            returnReservation.setPromotionId(mainReservation.getPromotionId());
            returnReservation.setPromotionDiscountPercentage(mainReservation.getPromotionDiscountPercentage());
            returnReservation.setPassengerCount(mainReservation.getPassengerCount());
            returnReservation.setCompanionNames(mainReservation.getCompanionNames());
            returnReservation.setPaymentVerified(mainReservation.getPaymentVerified());
            returnReservation.setRequiresInvoice(requiresInvoice);
            returnReservation.setStatus(mainReservation.getStatus());
            returnReservation.setSource(mainReservation.getSource());
            returnReservation.setRoundTrip(true);
            returnReservation.setTripType(mainReservation.getTripType());
            returnReservation.setTripCategory(mainReservation.getTripCategory());
            returnReservation.setOriginCustom(mainReservation.getDestinationCustom());
            returnReservation.setDestinationCustom(mainReservation.getOriginCustom());
            returnReservation.setCustomPrice(mainReservation.getCustomPrice());
            returnReservation.setCustomPriceIsTotal(mainReservation.isCustomPriceIsTotal());
            returnReservation.setSpecialWhatsappAllowed(mainReservation.isSpecialWhatsappAllowed());
            returnReservation.setPaymentStatus(mainReservation.getPaymentStatus());
            String returnDirection = oppositeDirection(outboundDirection);
            returnReservation.setRouteDirection(returnDirection);
            returnReservation.setReservationCode(codigoBase + "-" + returnDirection);
            returnReservation.setBookingGroupCode(codigoBase);
            returnReservation.setPaymentConfirmedAt(mainReservation.getPaymentConfirmedAt());
            returnReservation.setPaymentReceiptUrl(mainReservation.getPaymentReceiptUrl());
            returnReservation.setDepartureSchedule(returnDepartureSchedule);

            Reservation savedReturn = reservationRepository.save(returnReservation);
            savedReservations.add(savedReturn);

            ReservationEvent eventVuelta = ReservationEvent.builder()
                    .reservationId(savedReturn.getId())
                    .eventType("RESERVATION_CREATED")
                    .description("Tramo de " + returnDirection
                            + " registrado bajo el grupo " + codigoBase)
                    .triggeredBy("API_SYSTEM").build();
                    reservationEventRepository.save(eventVuelta);
        }

        if (savedReservations.stream().allMatch(Reservation::isPaymentValidatedForBilling)) {
            BookingInvoiceAmount.recordApproval(
                    BookingInvoiceAmount.primaryReservation(savedReservations, savedMain), savedReservations);
        }
        notificationEvents.publishEvent(com.lunaris.ansenuza.domain.model.OperatorNotification.reservation(savedReservations));
        return savedReservations;
    }

    @Transactional
    public void queueSpecialReturnNotice(Reservation reservation) {
        if (!reservation.isSpecialTrip() || !reservation.permitsTripWhatsApp()) return;
        reservation.setManualConfirmationSentAt(null);
        reservation.setManualNotificationPending(true);
        reservationRepository.saveAndFlush(reservation);
        notificationEvents.publishEvent(new com.lunaris.ansenuza.domain.model.ManualReservationCreated(reservation.getId()));
    }

    private static String newSpecialReservationCode() {
        // Base de 13 caracteres: incluso el sufijo -VUELTA cabe en VARCHAR(20).
        return "ESP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 9).toUpperCase(java.util.Locale.ROOT);
    }

    private String routeDirection(String pickupLocality, String destination) {
        boolean fromCordoba = TripRouteCalculatorService.isCordoba(pickupLocality);
        boolean toCordoba = TripRouteCalculatorService.isCordoba(destination);
        if (fromCordoba == toCordoba) {
            // Los viajes especiales (por ejemplo, aeropuerto) pueden no pertenecer al
            // corredor regular. Conservamos el comportamiento legado IDA.
            return "IDA";
        }
        return fromCordoba ? "VUELTA" : "IDA";
    }

    private String oppositeDirection(String direction) {
        return "IDA".equals(direction) ? "VUELTA" : "IDA";
    }

    /** Revalida dentro de la transacción de escritura, cubriendo también el API web. */
    private void lockAndValidateCapacity(Reservation reservation) {
        if (capacityLockRepository == null || reservation.getTravelDate() == null) {
            return;
        }
        lockAndValidateCapacity(reservation.getTravelDate(), reservation.getDepartureSchedule(),
                reservation.getPickupLocality(), reservation.getTotalSeats());
    }

    private void lockAndValidateCapacity(LocalDate travelDate, String departureSchedule,
            String pickupLocality, int requestedSeats) {
        lockAndValidateCapacity(travelDate, departureSchedule, pickupLocality, requestedSeats, java.util.Set.of());
    }

    private void lockAndValidateCapacity(LocalDate travelDate, String departureSchedule,
            String pickupLocality, int requestedSeats, java.util.Set<UUID> excluded) {
        if (capacityLockRepository == null || travelDate == null) return;
        if (TripRouteCalculatorService.isCordoba(pickupLocality)
                && (departureSchedule == null || departureSchedule.isBlank())) {
            for (String block : List.of("14:00", "17:30")) {
                lockAndValidateCapacity(travelDate, block, pickupLocality, requestedSeats, excluded);
            }
            return;
        }
        String schedule = departureSchedule == null
                || departureSchedule.isBlank()
                ? "03:00 AM" : departureSchedule.trim();
        String direction = TripRouteCalculatorService.isCordoba(pickupLocality)
                ? "RETURN" : "OUTBOUND";
        String key = travelDate + "|" + ("RETURN".equals(direction) ? "DAY" : ReturnCapacityPolicy.normalizeSchedule(schedule))
                + "|" + direction;
        capacityLockRepository.ensureExists(key);
        if (capacityLockRepository.findForUpdate(key) == null) {
            throw new DomainValidationException("No se pudo bloquear la capacidad del turno.");
        }
        long available = "RETURN".equals(direction)
                ? ReturnCapacityPolicy.availableSeats(reservationRepository, travelDate, schedule,
                        com.lunaris.ansenuza.shared.ArgentinaTime.now(), excluded)
                : 19 - (excluded.isEmpty() ? reservationRepository.countReservedSeats(travelDate, schedule)
                        : reservationRepository.countReservedSeatsExcluding(travelDate, schedule, excluded));
        if (requestedSeats > available) {
            throw new com.lunaris.ansenuza.domain.exception.SeatCapacityExceededException(
                    "No hay asientos suficientes para el turno seleccionado.");
        }
    }

    @Transactional
    public Reservation verifyPayment(UUID id) {
        Reservation initial = reservationRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Reserva no encontrada: " + id));
        String groupCode = initial.getBookingGroupCode() != null && !initial.getBookingGroupCode().isBlank()
                ? initial.getBookingGroupCode() : paymentGroupCode(initial.getReservationCode());
        List<Reservation> group = groupCode == null
                ? List.of(reservationRepository.findByIdForUpdate(id)
                        .orElseThrow(() -> new IllegalArgumentException("Reserva no encontrada: " + id)))
                : reservationRepository.findReservationGroupForUpdate(groupCode);
        Reservation selected = group.stream().filter(item -> id.equals(item.getId())).findFirst()
                .orElseThrow(() -> new IllegalStateException("El grupo de reserva está incompleto."));
        if (!ReservationUpdateCapacityService.active(selected)) {
            throw new DomainValidationException("No se puede aprobar el pago de un tramo cancelado o vencido.");
        }
        group = group.stream().filter(ReservationUpdateCapacityService::active).toList();
        var primary = BookingInvoiceAmount.primaryReservation(group, selected);
        String approval = BookingInvoiceAmount.recordApproval(primary, group);
        LocalDateTime confirmedAt = com.lunaris.ansenuza.shared.ArgentinaTime.now();
        group.forEach(reservation -> {
            reservation.setPaymentVerified(true);
            if (reservation.getPaymentConfirmedAt() == null) reservation.setPaymentConfirmedAt(confirmedAt);
            reservation.synchronizePaymentAndBilling();
        });
        reservationRepository.saveAllAndFlush(group);
        reservationEventRepository.save(ReservationEvent.builder().reservationId(primary.getId())
                .eventType("PAYMENT_VERIFIED").description(approval).triggeredBy("OPERATOR").build());
        return selected;
    }

    private String paymentGroupCode(String reservationCode) {
        if (reservationCode == null || !(reservationCode.endsWith("-IDA")
                || reservationCode.endsWith("-VUELTA"))) return null;
        return reservationCode.replaceFirst("-(IDA|VUELTA)$", "");
    }

    private String cleanLocality(String locality) {
        return locality == null ? "" : locality.trim();
    }

    private String localityPrefix(String locality) {
        if (locality == null || locality.isBlank()) {
            return "LUN";
        }
        String normalized = Normalizer.normalize(locality, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .replaceAll("[^A-Za-z]", "")
                .toUpperCase();
        if (normalized.isEmpty()) {
            return "LUN";
        }
        return normalized.substring(0, Math.min(3, normalized.length()));
    }

    private void normalizePassengerName(Passenger passenger) {
        if (passenger == null || passenger.getFirstName() == null) {
            return;
        }
        boolean missingLastName = passenger.getLastName() == null
                || passenger.getLastName().isBlank()
                || "Sin apellido".equalsIgnoreCase(passenger.getLastName().trim());
        String fullName = passenger.getFirstName().trim().replaceAll("\\s+", " ");
        int separator = fullName.lastIndexOf(' ');
        if (missingLastName && separator > 0) {
            passenger.setFirstName(fullName.substring(0, separator));
            passenger.setLastName(fullName.substring(separator + 1));
            passengerRepository.save(passenger);
        }
    }

    // 🗑️ BAJA LÓGICA ATÓMICA CON CASCADA DE TODO EL GRUPO DE RESERVA
    @Transactional
    public CancellationResult cancelReservation(UUID id, String triggeredBy) {
        Reservation reservation = reservationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Reserva no encontrada: " + id));
        if ("CANCELLED".equalsIgnoreCase(reservation.getStatus())) {
            return new CancellationResult(false, BigDecimal.ZERO);
        }
        assertNotCompleted(reservation);
        assertCancellationAllowed(reservation, triggeredBy);

        List<Reservation> group = cancellationGroup(reservation);
        var associated = group.stream().filter(leg -> leg != reservation)
                .filter(leg -> !"CANCELLED".equalsIgnoreCase(leg.getStatus())).toList();
        if (isOutboundLeg(reservation) && isUsed(reservation)) {
            if (associated.isEmpty()) {
                throw new DomainValidationException(
                        "La ida ya fue utilizada y no posee una vuelta disponible para cancelar.");
            }
            BigDecimal credited = associated.stream()
                    .map(leg -> cancelReturnOnly(leg, reservation, triggeredBy, group))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            return new CancellationResult(credited.signum() > 0, credited);
        }

        if (isReturnLeg(reservation)) {
            var consumedOutbound = associated.stream().filter(this::isOutboundLeg)
                    .filter(this::isUsed).findFirst();
            if (consumedOutbound.isPresent()) {
                BigDecimal credited = cancelReturnOnly(reservation, consumedOutbound.get(), triggeredBy, group);
                return new CancellationResult(credited.signum() > 0, credited);
            }
        }

        for (Reservation leg : associated) {
            assertCancellationAllowed(leg, triggeredBy);
            assertNotCompleted(leg);
        }
        Passenger passenger = lockPassenger(reservation.getPassenger());
        BigDecimal credited = BigDecimal.ZERO;
        for (Reservation leg : group) {
            if ("CANCELLED".equalsIgnoreCase(leg.getStatus())) continue;
            BigDecimal refund = refundableAmount(leg, recognizedPaymentForRefund(leg, group));
            markCancelled(leg);
            credited = credited.add(refund);
            reservationEventRepository.save(ReservationEvent.builder()
                    .reservationId(leg.getId())
                    .eventType(refund.signum() > 0 ? "CANCELLED_CREDIT_ACCRUED"
                            : "CANCELLED_WITHOUT_REFUND_UNVERIFIED_PAYMENT")
                    .description("Reserva " + leg.getReservationCode() + " dada de baja. Pago verificado anteriormente: "
                            + Boolean.TRUE.equals(leg.getPaymentVerified()))
                    .triggeredBy(triggeredBy)
                    .build());
        }
        credit(passenger, credited);
        return new CancellationResult(Boolean.TRUE.equals(reservation.getPaymentVerified()), credited);
    }

    @Transactional
    public void cancelOneUnusedReturnSeat(UUID id, String triggeredBy) {
        Reservation reservation = reservationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Reserva no encontrada: " + id));
        assertNotCompleted(reservation);
        assertCancellationAllowed(reservation, triggeredBy);
        if (!isReturnLeg(reservation)) {
            throw new DomainValidationException("La baja parcial solo se permite sobre una vuelta.");
        }
        int totalSeats = reservation.getTotalSeats();
        int returnedSeats = returnedSeats(reservation);
        if (totalSeats - returnedSeats <= 0) {
            throw new ReservationAlreadyCompletedException();
        }
        normalizeRefundShares(reservation);
        BigDecimal totalAmount = amountWithExtras(reservation);
        BigDecimal seatAmount = totalAmount.divide(
                BigDecimal.valueOf(totalSeats), 2, RoundingMode.HALF_UP);
        BigDecimal paidBefore = reservation.recognizedPaymentForRefund();
        BigDecimal seatPaid = paidBefore.divide(BigDecimal.valueOf(totalSeats), 2, RoundingMode.HALF_UP).min(paidBefore);
        BigDecimal balanceBefore = usedBalance(reservation);
        BigDecimal seatBalance = balanceBefore.divide(BigDecimal.valueOf(totalSeats), 2, RoundingMode.HALF_UP).min(balanceBefore);
        Passenger passenger = lockPassenger(reservation.getPassenger());
        reservation.setPassenger(passenger);
        reservation.setPassengerCount(totalSeats - 1);
        BigDecimal remainingAmount = totalAmount.subtract(seatAmount);
        BigDecimal existingExtra = reservation.getExtraAmount() == null
                ? BigDecimal.ZERO : reservation.getExtraAmount();
        BigDecimal remainingExtra = existingExtra.min(remainingAmount.max(BigDecimal.ZERO));
        reservation.setAmount(remainingAmount.subtract(remainingExtra));
        reservation.setExtraAmount(remainingExtra);
        reservation.setUsedBalance(balanceBefore.subtract(seatBalance));
        reservation.setRecognizedPaidAmount(paidBefore.subtract(seatPaid));
        if (reservation.hasVerifiedPayment()) {
            reservation.setApprovedPaymentAmount(paidBefore.subtract(seatPaid));
        }
        if (returnedSeats > 0) {
            reservation.setTravelStatus(Reservation.TravelStatus.PARTIALLY_COMPLETED);
        }
        reservationRepository.saveAndFlush(reservation);
        BigDecimal refund = seatPaid.add(seatBalance);
        boolean refundable = refund.signum() > 0;
        credit(passenger, refund);
        reservationEventRepository.save(ReservationEvent.builder()
                .reservationId(id)
                .eventType(refundable ? "RETURN_SEAT_CANCELLED"
                        : "CANCELLED_WITHOUT_REFUND_UNVERIFIED_PAYMENT")
                .description(refundable
                        ? "Cancelación de una plaza de vuelta no utilizada."
                        : "Plaza cancelada sin saldo a favor porque el pago no estaba verificado.")
                .triggeredBy(triggeredBy)
                .build());
    }

    private BigDecimal cancelReturnOnly(Reservation returnReservation, Reservation consumedOutbound,
            String triggeredBy, List<Reservation> group) {
        assertNotCompleted(returnReservation);
        assertCancellationAllowed(returnReservation, triggeredBy);
        BigDecimal refund = refundableAmount(returnReservation, recognizedPaymentForRefund(returnReservation, group));
        boolean refundable = refund.signum() > 0;
        Passenger passenger = lockPassenger(returnReservation.getPassenger());
        BigDecimal oneWayAdjustment = refundable && pricingAndScheduleService != null
                ? pricingAndScheduleService.calculateOneWaySurcharge(
                        consumedOutbound.getTotalSeats()).min(refund)
                : BigDecimal.ZERO;
        refund = refund.subtract(oneWayAdjustment).max(BigDecimal.ZERO);
        markCancelled(returnReservation);
        credit(passenger, refund);
        reservationEventRepository.save(ReservationEvent.builder()
                .reservationId(returnReservation.getId())
                .eventType(refundable ? "RETURN_CANCELLED_AFTER_OUTBOUND"
                        : "CANCELLED_WITHOUT_REFUND_UNVERIFIED_PAYMENT")
                .description(refundable
                        ? "Solo se canceló y acreditó la porción no utilizada de la vuelta."
                        : "La vuelta se canceló sin saldo a favor porque el pago no estaba verificado.")
                .triggeredBy(triggeredBy)
                .build());
        if (oneWayAdjustment.signum() > 0) {
            BigDecimal existingExtra = consumedOutbound.getExtraAmount() == null
                    ? BigDecimal.ZERO : consumedOutbound.getExtraAmount();
            consumedOutbound.setExtraAmount(existingExtra.add(oneWayAdjustment));
            reservationRepository.saveAndFlush(consumedOutbound);
            reservationEventRepository.save(ReservationEvent.builder()
                    .reservationId(consumedOutbound.getId())
                    .eventType("ONE_WAY_REPRICED_AFTER_RETURN_CANCELLATION")
                    .description("Reliquidación de tarifa solo ida descontada del reintegro: "
                            + oneWayAdjustment)
                    .triggeredBy(triggeredBy)
                    .build());
        }
        if (refundable && refund.signum() > 0) {
            log.info("Saldo de {} acreditado al pasajero {}", refund, passenger.getPhone());
        } else if (!refundable) {
            log.info("Reserva {} cancelada SIN reembolso porque el pago no estaba verificado (payment_verified=false).",
                    returnReservation.getReservationCode());
        }
        return refund;
    }

    private void markCancelled(Reservation leg) {
        leg.setStatus("CANCELLED");
        leg.setTravelStatus(Reservation.TravelStatus.CANCELED);
        reservationRepository.saveAndFlush(leg);
    }

    private List<Reservation> cancellationGroup(Reservation selected) {
        var group = new ArrayList<Reservation>();
        group.add(selected);
        String code = BookingInvoiceAmount.groupCode(selected);
        if (code.startsWith("UUID:")) return group;
        var linked = reservationRepository.findReservationGroupForUpdate(code);
        linked.stream().filter(leg -> !java.util.Objects.equals(leg.getId(), selected.getId()))
                .forEach(group::add);
        return group;
    }

    private BigDecimal recognizedPaymentForRefund(Reservation leg, List<Reservation> group) {
        if (!leg.isAmountIsGroupTotal() || !leg.hasVerifiedPayment()) {
            return leg.recognizedPaymentForRefund();
        }
        var shared = sharedTotalLegs(group);
        var primary = shared.getFirst();
        BigDecimal extra = approvedSharedExtra(leg, primary);
        BigDecimal approvedBase = primary.getApprovedPaymentAmount() == null
                ? sharedBase(shared)
                : primary.getApprovedPaymentAmount().subtract(approvedSharedExtra(primary, primary));
        return sharedPortion(approvedBase, leg, shared).add(extra);
    }

    private List<Reservation> sharedTotalLegs(List<Reservation> group) {
        var shared = group.stream().filter(Reservation::isAmountIsGroupTotal)
                .sorted(java.util.Comparator.comparing(Reservation::getReservationCode,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                        .thenComparing(Reservation::getId))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        var primary = BookingInvoiceAmount.primaryReservation(shared, shared.getFirst());
        shared.remove(primary);
        shared.addFirst(primary);
        return shared;
    }

    private BigDecimal sharedBase(List<Reservation> shared) {
        return BookingInvoiceAmount.total(shared).subtract(shared.stream()
                .map(this::extraAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private BigDecimal approvedSharedExtra(Reservation leg, Reservation primary) {
        BigDecimal approved = leg.getApprovedPaymentAmount();
        if (approved == null) return extraAmount(leg);
        // V143 guarda base y extra en el tramo principal, y solo el extra en los demás.
        return leg == primary ? extraAmount(leg).min(approved) : approved;
    }

    private BigDecimal sharedPortion(BigDecimal base, Reservation leg, List<Reservation> shared) {
        int index = shared.indexOf(leg);
        return prorated(base, index + 1, shared.size()).subtract(prorated(base, index, shared.size()));
    }

    private BigDecimal prorated(BigDecimal amount, int seats, int totalSeats) {
        return amount.multiply(BigDecimal.valueOf(seats))
                .divide(BigDecimal.valueOf(totalSeats), 2, RoundingMode.HALF_UP);
    }

    /** Antes de achicar un tramo, guarda importes por tramo para que las bajas sucesivas no redistribuyan el total. */
    private void normalizeRefundShares(Reservation reservation) {
        if (!reservation.isAmountIsGroupTotal()) return;
        var group = cancellationGroup(reservation);
        var shared = sharedTotalLegs(group);
        BigDecimal base = sharedBase(shared);
        var payments = shared.stream().map(leg -> recognizedPaymentForRefund(leg, group)).toList();
        for (int i = 0; i < shared.size(); i++) {
            Reservation leg = shared.get(i);
            leg.setAmount(sharedPortion(base, leg, shared));
            if (leg.hasVerifiedPayment()) leg.setApprovedPaymentAmount(payments.get(i));
            leg.setAmountIsGroupTotal(false);
        }
        reservationRepository.saveAll(shared);
    }

    private BigDecimal extraAmount(Reservation reservation) {
        return reservation.getExtraAmount() == null ? BigDecimal.ZERO : reservation.getExtraAmount();
    }

    private BigDecimal refundableAmount(Reservation reservation, BigDecimal recognizedPayment) {
        BigDecimal paidAmount = usedBalance(reservation).add(recognizedPayment);
        if (paidAmount.signum() == 0) {
            return BigDecimal.ZERO;
        }
        if (!isReturnLeg(reservation)) {
            return isUsed(reservation) ? BigDecimal.ZERO : paidAmount;
        }
        int totalSeats = reservation.getTotalSeats();
        int unusedSeats = Math.max(0, totalSeats - returnedSeats(reservation));
        return prorated(paidAmount, unusedSeats, totalSeats);
    }

    private void credit(Passenger passenger, BigDecimal amount) {
        if (passenger == null || amount.signum() <= 0) {
            return;
        }
        BigDecimal balance = passenger.getCurrentBalance() == null
                ? BigDecimal.ZERO
                : passenger.getCurrentBalance();
        passenger.setCurrentBalance(balance.add(amount));
        passengerRepository.saveAndFlush(passenger);
    }

    private BigDecimal amount(Reservation reservation) {
        return reservation.getAmount() == null ? BigDecimal.ZERO : reservation.getAmount();
    }

    private int returnedSeats(Reservation reservation) {
        return reservation.getReturnedPassengerCount() == null
                ? 0
                : Math.max(0, reservation.getReturnedPassengerCount());
    }

    /**
     * Un comprobante o estado no prueban dinero externo. El saldo previamente
     * debitado sí es valor realizado y debe poder restituirse.
     */
    public boolean isRefundEligible(Reservation reservation) {
        return reservation != null && (reservation.recognizedPaymentForRefund().signum() > 0
                || usedBalance(reservation).signum() > 0);
    }

    private Passenger lockPassenger(Passenger passenger) {
        if (passenger == null || passenger.getId() == null) {
            return passenger;
        }
        // En una transacción real la consulta bloquea la fila; si el adaptador no
        // devuelve una entidad (por ejemplo, una reserva recién creada en el mismo
        // flujo), conservamos la instancia administrada para no perder el saldo.
        return passengerRepository.findByIdForUpdate(passenger.getId()).orElse(passenger);
    }

    private BigDecimal amountWithExtras(Reservation reservation) {
        return amount(reservation).add(reservation.getExtraAmount() == null
                ? BigDecimal.ZERO : reservation.getExtraAmount());
    }

    private BigDecimal usedBalance(Reservation reservation) {
        return reservation.getUsedBalance() == null ? BigDecimal.ZERO : reservation.getUsedBalance();
    }

    private boolean isUsed(Reservation reservation) {
        return reservation.getTravelStatus() == Reservation.TravelStatus.ONBOARD
                || reservation.getTravelStatus() == Reservation.TravelStatus.BOARDED
                || reservation.getTravelStatus() == Reservation.TravelStatus.ONBOARDED
                || reservation.getTravelStatus() == Reservation.TravelStatus.REALIZED
                || reservation.getTravelStatus() == Reservation.TravelStatus.COMPLETED
                || reservation.getTravelStatus() == Reservation.TravelStatus.REALIZED
                || reservation.getTravelDate() != null
                && reservation.getTravelDate().isBefore(
                        com.lunaris.ansenuza.shared.ArgentinaTime.today());
    }

    private boolean isOutboundLeg(Reservation reservation) {
        return reservation.getReservationCode() != null
                && reservation.getReservationCode().endsWith("-IDA");
    }

    private boolean isReturnLeg(Reservation reservation) {
        return reservation.getReservationCode() != null
                && reservation.getReservationCode().endsWith("-VUELTA");
    }

    private void assertNotCompleted(Reservation reservation) {
        if ("COMPLETED".equalsIgnoreCase(reservation.getStatus())
                || reservation.getTravelStatus() == Reservation.TravelStatus.COMPLETED
                || isReturnLeg(reservation)
                && returnedSeats(reservation) >= reservation.getTotalSeats()) {
            throw new ReservationAlreadyCompletedException();
        }
    }

    private void assertCancellationAllowed(Reservation reservation, String triggeredBy) {
        Reservation.TravelStatus travelStatus = reservation.getTravelStatus();
        if (travelStatus == Reservation.TravelStatus.ONBOARD
                || travelStatus == Reservation.TravelStatus.BOARDED
                || travelStatus == Reservation.TravelStatus.ONBOARDED
                || travelStatus == Reservation.TravelStatus.IN_PROGRESS
                || travelStatus == Reservation.TravelStatus.COMPLETED
                || travelStatus == Reservation.TravelStatus.REALIZED) {
            if ("BOT_WHATSAPP".equalsIgnoreCase(triggeredBy)) {
                throw new DomainValidationException(
                        "⚠️ Ya te encontrás a bordo o tu viaje ya finalizó. No es posible cancelar este servicio.");
            }
            throw new IllegalStateException(
                    "No se puede cancelar la reserva porque la ruta ya fue enviada al chofer o el viaje está en curso.");
        }
        if (travelStatus == Reservation.TravelStatus.ROUTE_SENT || reservation.getDriver() != null) {
            if ("BOT_WHATSAPP".equalsIgnoreCase(triggeredBy)) {
                throw new DomainValidationException(
                        "⚠️ Tu viaje ya fue asignado al chofer y la ruta está en curso. "
                                + "Para cancelar o modificar tu reserva, por favor comunicate con un operador.");
            }
            throw new IllegalStateException(
                    "No se puede cancelar la reserva porque la ruta ya fue enviada al chofer o el viaje está en curso.");
        }
    }

    public static String normalizeOpenReturnSchedule(String rawSchedule) {
        if (rawSchedule == null || !rawSchedule.trim().toUpperCase(java.util.Locale.ROOT)
                .matches("(?:[01]\\d|2[0-3]):[0-5]\\d(?: AM| PM)?")) {
            throw new DomainValidationException("El horario de regreso debe tener formato HH:mm (00:00 a 23:59).");
        }
        String schedule = rawSchedule.trim().toUpperCase(java.util.Locale.ROOT);
        if (schedule.endsWith(" AM") || schedule.endsWith(" PM")) return schedule;
        return schedule + (Integer.parseInt(schedule.substring(0, 2)) < 12 ? " AM" : " PM");
    }

    @Transactional
    public Reservation scheduleOpenReturn(UUID id,
            com.lunaris.ansenuza.infrastructure.web.dto.reservation.ScheduleOpenReturnRequest request,
            String pickupAddress, com.lunaris.ansenuza.domain.model.Driver assignedDriver) {
        Reservation original = reservationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new DomainValidationException("Reserva no encontrada."));
        assertNotCompleted(original);
        if (original.getTravelStatus() != Reservation.TravelStatus.OPEN_RETURN
                && !LocalDate.of(2099, 12, 31).equals(original.getTravelDate())) {
            throw new DomainValidationException("La vuelta ya fue programada.");
        }
        if (request.travelDate() == null || LocalDate.of(2099, 12, 31).equals(request.travelDate())) {
            throw new DomainValidationException("Indicá la fecha definitiva de regreso.");
        }
        int cantidadVuelven = request.cantidadVuelven();
        if (cantidadVuelven < 1 || cantidadVuelven > original.getTotalSeats()) {
            throw new DomainValidationException("La cantidad que regresa debe estar entre 1 y los asientos pendientes.");
        }
        String description = request.returnScheduleDescription();
        if (description != null) {
            description = description.trim();
            if (description.length() > 500 || description.chars().anyMatch(Character::isISOControl)) {
                throw new DomainValidationException("La descripción horaria admite hasta 500 caracteres, sin caracteres de control.");
            }
            if (description.isBlank()) description = null;
        }
        LocalDate travelDate = request.travelDate();
        Reservation scheduledReturn;
        int asientosOriginales = original.getPassengerCount() != null ? original.getPassengerCount() : 1;
        String normalizedSchedule = normalizeOpenReturnSchedule(request.returnCustomTime() != null && !request.returnCustomTime().isBlank()
                ? request.returnCustomTime() : request.departureSchedule());

        if (!original.isSpecialTrip()) {
            lockAndValidateCapacity(travelDate, normalizedSchedule, original.getPickupLocality(),
                    cantidadVuelven, java.util.Set.of(id));
        }
        // A. Si eligen volver MENOS pasajeros de los que tiene el grupo actualmente (Split por Bloque)
        if (cantidadVuelven < asientosOriginales) {
            normalizeRefundShares(original);
            BigDecimal approved = original.getApprovedPaymentAmount();
            BigDecimal approvedForBlock = approved == null ? null
                    : prorated(approved, cantidadVuelven, asientosOriginales);
            if (approved != null) original.setApprovedPaymentAmount(approved.subtract(approvedForBlock));
            java.math.BigDecimal montoTotal = original.getAmount() != null ? original.getAmount() : java.math.BigDecimal.ZERO;
            java.math.BigDecimal valorButacaIndividual = montoTotal.divide(java.math.BigDecimal.valueOf(asientosOriginales), 2, java.math.RoundingMode.HALF_UP);
            java.math.BigDecimal montoBloqueDesglosado = valorButacaIndividual.multiply(java.math.BigDecimal.valueOf(cantidadVuelven));

            // Restamos el bloque que se va del registro base que se queda en "Vueltas Abiertas"
            original.setPassengerCount(asientosOriginales - cantidadVuelven);
            original.setAmount(montoTotal.subtract(montoBloqueDesglosado));
            reservationRepository.saveAndFlush(original);

            // Generamos la nueva fila física en la base de datos para los pasajeros que sí viajan
            Reservation tramoIndependiente = new Reservation();
            tramoIndependiente.setPassenger(original.getPassenger());
            tramoIndependiente.setTripCategory(original.getTripCategory());
            tramoIndependiente.setOriginCustom(original.getOriginCustom());
            tramoIndependiente.setDestinationCustom(original.getDestinationCustom());
            tramoIndependiente.setCustomPrice(original.getCustomPrice());
            tramoIndependiente.setCustomPriceIsTotal(original.isCustomPriceIsTotal());
            tramoIndependiente.setSpecialWhatsappAllowed(original.isSpecialWhatsappAllowed());
            tramoIndependiente.setTravelDate(travelDate);
            tramoIndependiente.setPickupLocality(original.getPickupLocality());
            tramoIndependiente.setPickupAddress(pickupAddress != null && !pickupAddress.isBlank() ? pickupAddress : original.getPickupAddress());
            tramoIndependiente.setDestination(original.getDestination());
            tramoIndependiente.setAmount(montoBloqueDesglosado);
            tramoIndependiente.setApprovedPaymentAmount(approvedForBlock);
            tramoIndependiente.setPassengerCount(cantidadVuelven); // Cantidad exacta elegida por Martín
            tramoIndependiente.setStatus("CONFIRMED");
            tramoIndependiente.setRoundTrip(false); // Desactivado para evitar bucles de combo
            boolean paymentVerified = original.hasVerifiedPayment();
            if (original.isSpecialTrip() || original.getRecognizedPaidAmount() != null) {
                BigDecimal recognized = original.getRecognizedPaidAmount();
                if (recognized != null) {
                    BigDecimal creditedToBlock = prorated(recognized, cantidadVuelven, asientosOriginales);
                    original.setRecognizedPaidAmount(recognized.subtract(creditedToBlock));
                    tramoIndependiente.setRecognizedPaidAmount(creditedToBlock);
                }
                tramoIndependiente.setPaymentVerified(paymentVerified);
                tramoIndependiente.synchronizePaymentAndBilling();
            } else {
                tramoIndependiente.setPaymentVerified(true);
            }
            tramoIndependiente.setDriver(assignedDriver);
            tramoIndependiente.setReturnDate(travelDate);
            tramoIndependiente.setDepartureSchedule(normalizedSchedule);
            tramoIndependiente.setTravelStatus(Reservation.TravelStatus.PENDING);
            tramoIndependiente.setNotes(original.getNotes() != null ? original.getNotes() + " | Split Bloque" : "Split Bloque");

            String shortTimestamp = String.valueOf(System.currentTimeMillis()).substring(10);
            tramoIndependiente.setReservationCode("VTA-BLK-" + original.getId().toString().substring(0, 4) + "-" + shortTimestamp);
            tramoIndependiente.setBookingGroupCode(original.getBookingGroupCode() != null
                    ? original.getBookingGroupCode() : original.getReservationCode() == null
                    ? null : original.getReservationCode().replaceFirst("-(IDA|VUELTA)$", ""));
            tramoIndependiente.setReturnTimePreference(description);
            tramoIndependiente.setId(UUID.randomUUID());

            scheduledReturn = reservationRepository.saveAndFlush(tramoIndependiente);
            log.info("[Split Bloque] Se procesó el regreso de {} pasajeros. Quedan {} en espera.", cantidadVuelven, original.getPassengerCount());
        }
        // B. Si vuelven TODOS los pasajeros que quedaban en el grupo (Cierre definitivo)
        else {
            original.setFlexibleReturnTime(false);
            if (description != null) original.setReturnTimePreference(description);
            original.setTravelDate(travelDate);
            if (pickupAddress != null && !pickupAddress.isBlank()) original.setPickupAddress(pickupAddress);
            original.setRoundTrip(false); // Apagamos el flag de combo de raíz
            original.setReturnDate(travelDate);
            original.setDepartureSchedule(normalizedSchedule);
            original.setTravelStatus(Reservation.TravelStatus.PENDING);
            original.setStatus("CONFIRMED");
            original.setPaymentVerified(true);
            original.setDriver(assignedDriver);

            scheduledReturn = reservationRepository.saveAndFlush(original);
            log.info("[Cierre Grupo] Volvieron los últimos {} pasajeros del grupo.", cantidadVuelven);
        }
        return scheduledReturn;
    }

    @Transactional
    public Reservation updateReservation(UUID id, Reservation updatedData, String triggeredBy) {
        return reservationRepository.findById(id).map(reservation -> {
            assertNotCompleted(reservation);
            boolean manualReactivation = "ADMIN_PANEL".equals(triggeredBy)
                    && "CONFIRMED".equals(updatedData.getStatus())
                    && ("CANCELLED".equalsIgnoreCase(reservation.getStatus())
                        || reservation.getTravelStatus() == Reservation.TravelStatus.CANCELED
                        || reservation.getTravelStatus() == Reservation.TravelStatus.NO_SHOW);
            if (manualReactivation) {
                lockAndValidateCapacity(
                        updatedData.getTravelDate() != null ? updatedData.getTravelDate() : reservation.getTravelDate(),
                        updatedData.getDepartureSchedule() != null ? updatedData.getDepartureSchedule() : reservation.getDepartureSchedule(),
                        reservation.getPickupLocality(),
                        updatedData.getPassengerCount() != null ? updatedData.getPassengerCount() : reservation.getTotalSeats());
            }
            Reservation.TravelStatus requestedTravelStatus = updatedData.getTravelStatus();
            StringBuilder auditoriaDesc = new StringBuilder("Campos modificados: ");
            LocalDate fechaCentinela = LocalDate.of(2099, 12, 31);

            if (updatedData.getTravelDate() != null && !updatedData.getTravelDate().equals(reservation.getTravelDate())) {
                boolean schedulingOpenReturn = reservation.getTravelStatus()
                        == Reservation.TravelStatus.OPEN_RETURN
                        && !updatedData.getTravelDate().equals(fechaCentinela);
                auditoriaDesc.append(String.format("[Fecha: %s -> %s] ", reservation.getTravelDate(), updatedData.getTravelDate()));
                reservation.setTravelDate(updatedData.getTravelDate());
                if (schedulingOpenReturn && requestedTravelStatus == null) {
                    reservation.setTravelStatus(Reservation.TravelStatus.PENDING);
                }
                
                if (!updatedData.getTravelDate().equals(fechaCentinela) && reservation.getNotes() != null) {
                    reservation.setNotes(reservation.getNotes().replace("🛑 VUELTA ABIERTA - Pendiente confirmar fecha.", "🔄 Vuelta agendada:"));
                }
            }

            if (updatedData.getPickupAddress() != null) reservation.setPickupAddress(updatedData.getPickupAddress());
            if (updatedData.getPassengerCount() != null) reservation.setPassengerCount(updatedData.getPassengerCount());
            if (updatedData.getCompanionNames() != null) reservation.setCompanionNames(updatedData.getCompanionNames());
            if (updatedData.getAmount() != null) reservation.setAmount(updatedData.getAmount());
            
            boolean approvingPayment = Boolean.TRUE.equals(updatedData.getPaymentVerified());
            if (Boolean.FALSE.equals(updatedData.getPaymentVerified())) {
                reservation.setPaymentVerified(false);
            }
            if (updatedData.getStatus() != null) reservation.setStatus(updatedData.getStatus());
            if (updatedData.getNotes() != null) reservation.setNotes(updatedData.getNotes());
            if (requestedTravelStatus != null
                    && requestedTravelStatus != Reservation.TravelStatus.ONBOARD) {
                reservation.setTravelStatus(requestedTravelStatus);
            }

            if (manualReactivation) {
                resetManualState(reservation);
                auditoriaDesc.append("[Reserva reactivada manualmente] ");
            }

            Reservation saved;
            String paymentGroup = reservation.getBookingGroupCode() != null
                    && !reservation.getBookingGroupCode().isBlank()
                            ? reservation.getBookingGroupCode()
                            : paymentGroupCode(reservation.getReservationCode());
            if (approvingPayment) {
                saved = verifyPayment(id);
            } else if (updatedData.getPaymentVerified() != null && paymentGroup != null) {
                List<Reservation> lockedLinked = reservationRepository
                        .findByBookingGroupCodeForUpdate(paymentGroup);
                if (lockedLinked.isEmpty()) {
                    lockedLinked = reservationRepository.findReservationGroupForUpdate(paymentGroup);
                }
                final List<Reservation> linked = lockedLinked;
                linked.forEach(item -> {
                    item.setPaymentVerified(reservation.getPaymentVerified());
                    item.setStatus(reservation.getStatus());
                    item.setPaymentConfirmedAt(reservation.getPaymentConfirmedAt());
                    item.synchronizePaymentAndBilling();
                });
                reservationRepository.saveAllAndFlush(linked);
                saved = linked.stream().filter(item -> id.equals(item.getId()))
                        .findFirst().orElse(reservation);
            } else {
                saved = reservationRepository.saveAndFlush(reservation);
            }

            ReservationEvent updateEvent = ReservationEvent.builder()
                    .reservationId(saved.getId())
                    .eventType("RESERVATION_UPDATED")
                    .description(auditoriaDesc.toString())
                    .triggeredBy(triggeredBy)
                    .build();
            reservationEventRepository.save(updateEvent);

            if (requestedTravelStatus == Reservation.TravelStatus.ONBOARD
                    && saved.getTravelStatus() != Reservation.TravelStatus.ONBOARD) {
                return onboardPassengerUseCase.updateTravelStatus(
                        saved.getId(), Reservation.TravelStatus.ONBOARD);
            }
            return saved;
        }).orElseThrow(() -> new IllegalArgumentException("No se encontró la reserva con ID: " + id));
    }

    /** Registra la tarifa acordada por un operador para un viaje inicialmente a cotizar. */
    @Transactional
    public Reservation updateAgreedAmount(UUID id, BigDecimal agreedAmount) {
        if (agreedAmount == null || agreedAmount.signum() <= 0) {
            throw new DomainValidationException("El importe acordado debe ser mayor a cero.");
        }
        Reservation reservation = reservationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new DomainValidationException("La reserva indicada no existe."));
        assertNotCompleted(reservation);
        if (!AirportTripDetector.isAirportTrip(
                reservation.getPickupLocality(), reservation.getDestination())
                && (reservation.getAmount() == null || reservation.getAmount().signum() != 0)
                && !"PENDING".equalsIgnoreCase(reservation.getStatus())) {
            throw new DomainValidationException(
                    "La edición rápida sólo está habilitada para viajes especiales pendientes de cotización.");
        }
        reservation.setAmount(agreedAmount);
        if ("PENDING".equalsIgnoreCase(reservation.getStatus())) {
            reservation.setStatus("PENDING_PAYMENT");
        }
        return reservationRepository.saveAndFlush(reservation);
    }
}
