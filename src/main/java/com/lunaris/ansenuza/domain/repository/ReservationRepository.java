package com.lunaris.ansenuza.domain.repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.Reservation.TravelStatus;
import jakarta.persistence.LockModeType;

public interface ReservationRepository extends JpaRepository<Reservation, UUID> {

    @Query("""
            SELECT r FROM Reservation r
            LEFT JOIN FETCH r.driver
            LEFT JOIN FETCH r.passenger
            WHERE r.travelDate >= :startDate AND r.travelDate < :endDate
            AND (:driverId IS NULL OR r.driver.id = :driverId)
            ORDER BY r.departureSchedule ASC, r.routeSequence ASC NULLS LAST, r.id ASC
            """)
    List<Reservation> findDriverAgenda(
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            @Param("driverId") UUID driverId);

    /** Lee solo la clave: evita cargar un estado de pago obsoleto antes de adquirir el bloqueo. */
    @Query("""
            select case
                when r.bookingGroupCode is not null and trim(r.bookingGroupCode) <> '' then r.bookingGroupCode
                when r.reservationCode like '%-VUELTA' then substring(r.reservationCode, 1, length(r.reservationCode) - 7)
                when r.reservationCode like '%-IDA' then substring(r.reservationCode, 1, length(r.reservationCode) - 4)
                else r.reservationCode end
            from Reservation r where r.id = :id
            """)
    Optional<String> findBillingGroupCodeById(@Param("id") UUID id);

    @Query("""
            select r from Reservation r
            left join fetch r.passenger left join fetch r.driver
            where r.travelDate = :date
            and r.tripCategory = com.lunaris.ansenuza.domain.model.TripCategory.SPECIAL
            and upper(coalesce(r.status, '')) not in ('CANCELLED', 'CANCELED', 'EXPIRED', 'REJECTED')
            order by r.departureSchedule, r.createdAt
            """)
    List<Reservation> findSpecialAgendaTrips(@Param("date") LocalDate date);

    List<Reservation> findByPassengerPhoneAndManualNotificationWaitingReplyTrue(String phone);

    @Query("""
            select r from Reservation r where r.manualNotificationPending = true
            and (r.manualNotificationAttemptAt is null or r.manualNotificationAttemptAt < :leaseExpired)
            and (r.manualNotificationWaitingReply = false or exists (
                select m.id from ChatMessage m where m.phoneNumber = r.passenger.phone
                and m.fromOperator = false and m.timestamp > :windowStart))
            order by r.createdAt
            """)
    List<Reservation> findRetryableManualNotifications(@Param("leaseExpired") LocalDateTime leaseExpired,
            @Param("windowStart") LocalDateTime windowStart, org.springframework.data.domain.Pageable pageable);


    @Query("""
           SELECT CASE WHEN COUNT(r) > 0 THEN true ELSE false END
           FROM Reservation r
           WHERE r.passenger.phone = :phone
             AND (r.promotionId = :promotionId OR r.promotionCode = :promotionCode)
             AND UPPER(COALESCE(r.status, '')) NOT IN
                 ('CANCELLED', 'CANCELED', 'REJECTED', 'EXPIRED')
           """)
    boolean existsActivePromotionUsageByPhone(
            @Param("phone") String phone,
            @Param("promotionId") UUID promotionId,
            @Param("promotionCode") String promotionCode);

    @Query("""
           SELECT r.id FROM Reservation r
           WHERE r.paymentVerified = false
             AND r.paymentExpiresAt IS NOT NULL
             AND r.paymentExpiresAt <= :now
             AND UPPER(r.status) IN ('PENDING_PAYMENT', 'PENDING_VERIFICATION')
           ORDER BY r.paymentExpiresAt
           """)
    List<UUID> findExpiredPaymentCandidateIds(
            @Param("now") LocalDateTime now, org.springframework.data.domain.Pageable pageable);

    @Query("""
           SELECT CASE WHEN COUNT(r) > 0 THEN true ELSE false END FROM Reservation r
           WHERE r.paymentReceiptUrl = :receiptUrl
             AND UPPER(COALESCE(r.status, '')) NOT IN ('CANCELLED', 'EXPIRED', 'REJECTED')
             AND (:groupCode IS NULL OR r.bookingGroupCode IS NULL
                  OR r.bookingGroupCode <> :groupCode)
           """)
    boolean existsActiveReceiptInAnotherGroup(
            @Param("receiptUrl") String receiptUrl, @Param("groupCode") String groupCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Reservation r where r.id in :ids")
    List<Reservation> findAllByIdForUpdate(@Param("ids") List<UUID> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Reservation r WHERE r.id IN :ids ORDER BY r.id")
    List<Reservation> findAllByIdInForUpdate(@Param("ids") List<UUID> ids);

    /** Reclamo atómico de un aviso: solamente una instancia puede obtener 1 fila. */
    @Modifying
    @Transactional
    @Query("UPDATE Reservation r SET r.returnAuditSentAt = :sentAt "
            + "WHERE r.id = :id AND (r.returnAuditSentAt IS NULL OR r.returnAuditSentAt < :dayStart)")
    int claimReturnAudit(@Param("id") UUID id, @Param("sentAt") LocalDateTime sentAt,
            @Param("dayStart") LocalDateTime dayStart);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.travelDate = :travelDate
           AND r.status = 'CONFIRMED'
           AND r.travelStatus <> com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.COMPLETED
           AND r.travelStatus <> com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.REALIZED
           """)
    List<Reservation> findConfirmedActiveByTravelDate(@Param("travelDate") LocalDate travelDate);

    @Query("""
           SELECT CASE WHEN COUNT(r) > 0 THEN true ELSE false END
           FROM Reservation r
           WHERE (LOWER(r.pickupLocality) = LOWER(:localityName)
                  OR LOWER(r.destination) = LOWER(:localityName))
           AND (r.status IS NULL OR UPPER(r.status) NOT IN ('CANCELLED', 'COMPLETED'))
           AND r.travelStatus <> com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.COMPLETED
           """)
    boolean existsActiveByLocality(@Param("localityName") String localityName);

    // 🌟 1. LA FIRMA CRUCIAL: Soluciona los errores de compilación de Maven en el Service
    boolean existsByReservationCode(String reservationCode);

    // 🤖 2. BUSCADOR POR CÓDIGO: Necesario para que el Bot valide y procese la BAJA (Opción 5)
    Optional<Reservation> findByReservationCode(String reservationCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Reservation r WHERE r.reservationCode = :reservationCode")
    Optional<Reservation> findByReservationCodeForUpdate(
            @Param("reservationCode") String reservationCode);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.bookingGroupCode = :groupCode
              OR (TRIM(COALESCE(r.bookingGroupCode, '')) = '' AND (
                  r.reservationCode = :groupCode
                  OR r.reservationCode = CONCAT(:groupCode, '-IDA')
                  OR r.reservationCode = CONCAT(:groupCode, '-VUELTA')))
           """)
    List<Reservation> findReservationGroup(@Param("groupCode") String groupCode);

    /** Incluye la fila principal legada cuyo código todavía no tiene sufijo. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT r.id FROM Reservation r
            WHERE r.id = :reservationId OR r.bookingGroupCode = :groupCode OR r.reservationCode = :groupCode
               OR r.reservationCode = CONCAT(:groupCode, '-IDA')
               OR r.reservationCode = CONCAT(:groupCode, '-VUELTA')
            ORDER BY r.reservationCode, r.id
            """)
    List<UUID> findUpdateGroupIdsForUpdate(@Param("groupCode") String groupCode,
            @Param("reservationId") UUID reservationId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Reservation r WHERE r.id = :id")
    Optional<Reservation> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
           SELECT r FROM Reservation r
           WHERE r.bookingGroupCode = :groupCode
              OR (TRIM(COALESCE(r.bookingGroupCode, '')) = '' AND (
                  r.reservationCode = :groupCode
                  OR r.reservationCode = CONCAT(:groupCode, '-IDA')
                  OR r.reservationCode = CONCAT(:groupCode, '-VUELTA')))
           ORDER BY r.reservationCode, r.id
           """)
    List<Reservation> findReservationGroupForUpdate(@Param("groupCode") String groupCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Reservation r WHERE r.bookingGroupCode = :groupCode ORDER BY r.createdAt, r.id")
    List<Reservation> findByBookingGroupCodeForUpdate(@Param("groupCode") String groupCode);

    // 📱 3. BUSCADOR POR TELÉFONO: Permite a la consulta del Bot (Opción 4) traer el historial por nro de celular
    @Query("""
           SELECT r FROM Reservation r
           WHERE r.passenger.phone = :phone
           ORDER BY r.travelDate ASC, r.departureSchedule ASC, r.createdAt DESC
           """)
    List<Reservation> findByPassengerPhone(@Param("phone") String phone);

    // 🤖 BUSCADOR PARA BOT: Trae las reservas activas confirmadas de un pasajero para poder listar en botones
    @Query("SELECT r FROM Reservation r WHERE r.passenger.phone = :phone AND r.status = :status")
    List<Reservation> findByPassengerPhoneAndStatus(@Param("phone") String phone, @Param("status") String status);

    // 🌟 4. LA SECUENCIA: Cuenta cuántas reservas hay en esa ruta exacta y fecha para armar el código base
    @Query("SELECT COUNT(r) FROM Reservation r WHERE r.pickupLocality = :origin AND r.destination = :dest AND r.travelDate = :date")
    long countSequenceByRouteAndDate(
        @Param("origin") String origin, 
        @Param("dest") String dest, 
        @Param("date") LocalDate date
    );

    @Query("""
           SELECT COALESCE(SUM(r.passengerCount), 0)
           FROM Reservation r
           WHERE r.pickupLocality = :pickupLocality
           AND r.tripCategory = com.lunaris.ansenuza.domain.model.TripCategory.REGULAR
           AND r.destination = :destination
           AND r.travelDate = :travelDate
           AND r.status = 'CONFIRMED'
           """)
    Integer countConfirmedPassengersByRouteAndDate(
            @Param("pickupLocality") String pickupLocality,
            @Param("destination") String destination,
            @Param("travelDate") LocalDate travelDate);

    // 🔄 Métodos preexistentes del repositorio
    List<Reservation> findByTravelDate(LocalDate travelDate);

    /** Conteos operativos por persona: una reserva de ida y vuelta no duplica al pasajero. */
    @Query("SELECT COUNT(DISTINCT r.passenger.id) FROM Reservation r "
            + "WHERE r.travelDate = :today AND r.status <> 'CANCELLED'")
    long countDistinctPassengersByTravelDate(@Param("today") LocalDate today);

    @Query("SELECT COUNT(DISTINCT r.passenger.id) FROM Reservation r "
            + "WHERE r.travelDate = :today AND r.status <> 'CANCELLED' "
            + "AND r.paymentVerified = true")
    long countDistinctPaidPassengersByTravelDate(@Param("today") LocalDate today);

    @Query("SELECT COUNT(DISTINCT r.passenger.id) FROM Reservation r "
            + "WHERE r.travelDate = :today AND r.status <> 'CANCELLED' "
            + "AND r.paymentVerified = false")
    long countDistinctPendingPassengersByTravelDate(@Param("today") LocalDate today);

    @Query("""
           SELECT DISTINCT r FROM Reservation r
           LEFT JOIN FETCH r.passenger
           WHERE r.tripCategory = com.lunaris.ansenuza.domain.model.TripCategory.REGULAR
           AND r.travelDate = :date
             AND UPPER(COALESCE(r.status, '')) NOT IN ('CANCELLED', 'REJECTED', 'EXPIRED')
             AND (r.travelStatus IS NULL OR r.travelStatus NOT IN (
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN,
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.COMPLETED,
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.REALIZED,
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.CANCELED,
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.NO_SHOW))
           ORDER BY r.routeDirection ASC, r.departureSchedule ASC, r.createdAt ASC
           """)
    List<Reservation> findDailyManifest(@Param("date") LocalDate date);

    @Query("""
           SELECT DISTINCT r FROM Reservation r
           LEFT JOIN FETCH r.passenger
           LEFT JOIN FETCH r.driver
           WHERE r.travelDate BETWEEN :startDate AND :endDate
           ORDER BY r.travelDate ASC, r.departureSchedule ASC
           """)
    List<Reservation> findAgendaBetween(
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    List<Reservation> findByTravelDateAndStatusNot(LocalDate travelDate, String status);

    @Query("""
           SELECT r FROM Reservation r
           LEFT JOIN FETCH r.passenger
           LEFT JOIN FETCH r.driver
           WHERE r.tripCategory = com.lunaris.ansenuza.domain.model.TripCategory.REGULAR
           AND r.travelDate = :travelDate
           AND (r.status IS NULL OR UPPER(r.status) <> 'CANCELLED')
           AND (r.travelStatus IS NULL OR r.travelStatus NOT IN (
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.COMPLETED,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.REALIZED,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.CANCELED,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.NO_SHOW))
           AND REPLACE(REPLACE(REPLACE(REPLACE(
               UPPER(COALESCE(r.departureSchedule, '03:00 AM')), ' ', ''), 'AM', ''), 'PM', ''), 'HS', '')
               = REPLACE(REPLACE(REPLACE(REPLACE(
                   UPPER(:schedule), ' ', ''), 'AM', ''), 'PM', ''), 'HS', '')
           AND ((:returnDirection = true
                 AND (LOWER(r.pickupLocality) LIKE '%córdoba%'
                      OR LOWER(r.pickupLocality) LIKE '%cordoba%'
                      OR LOWER(r.pickupLocality) LIKE '%aeropuerto%'
                      OR r.roundTrip = true
                      OR UPPER(TRIM(r.routeDirection)) = 'VUELTA'
                      OR UPPER(TRIM(r.reservationCode)) LIKE '%-VUELTA'))
                OR (:returnDirection = false
                 AND LOWER(r.pickupLocality) NOT LIKE '%córdoba%'
                 AND LOWER(r.pickupLocality) NOT LIKE '%cordoba%'
                 AND LOWER(r.pickupLocality) NOT LIKE '%aeropuerto%'
                 AND (LOWER(r.destination) LIKE '%córdoba%'
                      OR LOWER(r.destination) LIKE '%cordoba%'
                      OR LOWER(r.destination) LIKE '%aeropuerto%')))
           ORDER BY r.routeSequence ASC NULLS LAST, r.createdAt ASC
           """)
    List<Reservation> findActiveManifest(
            @Param("travelDate") LocalDate travelDate,
            @Param("schedule") String schedule,
            @Param("returnDirection") boolean returnDirection);

    List<Reservation> findByPassengerOrderByTravelDateAscDepartureScheduleAscCreatedAtDesc(
            Passenger passenger);

    List<Reservation> findByPassenger(Passenger passenger);

    @Query("""
           SELECT r FROM Reservation r
           LEFT JOIN FETCH r.passenger
           WHERE r.travelStatus =
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN
           AND (r.returnAuditSentAt IS NULL OR r.returnAuditSentAt < :dayStart)
           AND (r.status IS NULL OR UPPER(r.status) <> 'CANCELLED')
           ORDER BY r.createdAt
           """)
    List<Reservation> findReturnScheduleAuditCandidates(
            @Param("dayStart") LocalDateTime dayStart);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.passenger.phone = :phone
           AND r.travelStatus =
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN
           AND (r.status IS NULL OR UPPER(r.status) <> 'CANCELLED')
           ORDER BY r.createdAt DESC
           """)
    List<Reservation> findOpenReturnReservationsByPassengerPhone(@Param("phone") String phone);

    @Query("""
           SELECT COALESCE(SUM(CASE WHEN r.passengerCount IS NULL OR r.passengerCount < 1
                                   THEN 1 ELSE r.passengerCount END), 0)
           FROM Reservation r
           WHERE r.tripCategory = com.lunaris.ansenuza.domain.model.TripCategory.REGULAR
           AND r.travelDate = :date
           AND SUBSTRING(COALESCE(r.departureSchedule, '03:00 AM'), 1, 5) = SUBSTRING(:schedule, 1, 5)
           AND (r.status IS NULL OR UPPER(r.status) NOT IN ('CANCELLED', 'EXPIRED', 'REJECTED'))
           AND (r.travelStatus IS NULL OR r.travelStatus NOT IN (
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.CANCELED,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.NO_SHOW,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.COMPLETED))
           """)
    long countReservedSeats(
            @Param("date") LocalDate date,
            @Param("schedule") String schedule);

    /** Return legs, including undated returns linked to today's outbound leg. */
    @Query("""
           SELECT COALESCE(SUM(CASE WHEN r.passengerCount IS NULL OR r.passengerCount < 1
                                   THEN 1 ELSE r.passengerCount END), 0)
           FROM Reservation r
           WHERE r.tripCategory = com.lunaris.ansenuza.domain.model.TripCategory.REGULAR
           AND r.id NOT IN :excluded
           AND r.travelDate = :date
           AND SUBSTRING(COALESCE(r.departureSchedule, '03:00 AM'), 1, 5) = SUBSTRING(:schedule, 1, 5)
           AND (r.status IS NULL OR UPPER(r.status) NOT IN ('CANCELLED', 'EXPIRED', 'REJECTED'))
           AND (r.travelStatus IS NULL OR r.travelStatus NOT IN (
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.CANCELED,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.NO_SHOW,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.COMPLETED))
           """)
    long countReservedSeatsExcluding(
            @Param("date") LocalDate date,
            @Param("schedule") String schedule, @Param("excluded") java.util.Collection<UUID> excluded);

    /** Return legs, including undated returns linked to today's outbound leg. */
    @Query("""
           SELECT r FROM Reservation r
           LEFT JOIN FETCH r.passenger
           WHERE r.tripCategory = com.lunaris.ansenuza.domain.model.TripCategory.REGULAR
           AND (r.travelDate = :date OR
               (r.travelStatus = com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN
                AND EXISTS (SELECT o.id FROM Reservation o
                    WHERE o.travelDate = :date
                    AND (o.reservationCode = CONCAT(
                        SUBSTRING(r.reservationCode, 1, LENGTH(r.reservationCode) - 7), '-IDA')
                        OR EXISTS (SELECT s.groupCode FROM ReservationUpdateState s
                            WHERE s.groupCode = r.bookingGroupCode AND s.primaryReservationId = o.id))
                    AND UPPER(COALESCE(o.status, '')) NOT IN ('CANCELLED', 'CANCELED', 'EXPIRED', 'REJECTED'))))
           AND (UPPER(r.routeDirection) = 'VUELTA'
                OR LOWER(r.pickupLocality) LIKE '%cordoba%'
                OR LOWER(r.pickupLocality) LIKE '%córdoba%'
                OR LOWER(r.pickupLocality) LIKE '%aeropuerto%')
           AND UPPER(COALESCE(r.status, '')) NOT IN ('CANCELLED', 'CANCELED', 'EXPIRED', 'REJECTED')
           AND (r.travelStatus IS NULL OR r.travelStatus NOT IN (
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.CANCELED,
               com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.NO_SHOW))
           """)
    List<Reservation> findReturnCapacityCandidates(@Param("date") LocalDate date);

    // 📊 Suma pasajeros reales para las tarjetas del panel ignorando los 'CANCELLED'
    @Query("SELECT COALESCE(SUM(r.passengerCount), 0) FROM Reservation r " +
           "WHERE r.travelDate = :fecha " +
           "AND r.notes LIKE %:horario% " +
           "AND r.status != 'CANCELLED'")
    int countPassengersByReturnDateAndNotesContaining(@Param("fecha") LocalDate fecha, @Param("horario") String horario);

    // 🧾 Listado para el panel de Facturación (reservas con pago confirmado)
    List<Reservation> findByStatus(String status);

    @Query("""
           SELECT r FROM Reservation r
           LEFT JOIN FETCH r.passenger
           WHERE (r.paymentVerified = true
                  OR r.paymentStatus = com.lunaris.ansenuza.domain.model.PaymentStatus.PAID
                  OR UPPER(COALESCE(r.status, '')) = 'CONFIRMED'
                  OR r.recognizedPaidAmount > 0
                  OR (r.paymentReceiptUrl IS NOT NULL AND TRIM(r.paymentReceiptUrl) <> '' AND r.paymentReceiptUrl <> 'null'))
           AND UPPER(COALESCE(r.status, '')) NOT IN ('CANCELLED', 'CANCELED', 'REJECTED', 'EXPIRED')
           AND NOT EXISTS (
               SELECT billed.id FROM Reservation billed
               WHERE (billed.id = r.id OR
                   CASE
                       WHEN TRIM(COALESCE(billed.bookingGroupCode, '')) <> '' THEN billed.bookingGroupCode
                       WHEN billed.reservationCode LIKE '%-IDA' THEN SUBSTRING(billed.reservationCode, 1, LENGTH(billed.reservationCode) - 4)
                       WHEN billed.reservationCode LIKE '%-VUELTA' THEN SUBSTRING(billed.reservationCode, 1, LENGTH(billed.reservationCode) - 7)
                       ELSE billed.reservationCode
                   END =
                   CASE
                       WHEN TRIM(COALESCE(r.bookingGroupCode, '')) <> '' THEN r.bookingGroupCode
                       WHEN r.reservationCode LIKE '%-IDA' THEN SUBSTRING(r.reservationCode, 1, LENGTH(r.reservationCode) - 4)
                       WHEN r.reservationCode LIKE '%-VUELTA' THEN SUBSTRING(r.reservationCode, 1, LENGTH(r.reservationCode) - 7)
                       ELSE r.reservationCode
                   END)
               AND (billed.invoiceIssued = true OR EXISTS (
                   SELECT invoice.id FROM Invoice invoice WHERE invoice.reservationId = billed.id
               ))
           )
           """)
    List<Reservation> findPendingInvoiceReservations();

    // Los cobros legados con total replicado aportan un solo importe base por grupo.
    @Query(value = """
           WITH legacy_group_totals AS (
               SELECT MIN(payment_confirmed_at) AS confirmed_at, MAX(COALESCE(amount, 0)) AS amount
               FROM reservations
               WHERE payment_confirmed_at < :end AND approved_payment_amount IS NULL
                 AND amount_is_group_total = true
                 AND UPPER(COALESCE(status, '')) NOT IN ('CANCELLED', 'CANCELED', 'REJECTED', 'EXPIRED')
               GROUP BY COALESCE(NULLIF(TRIM(booking_group_code), ''),
                   CASE
                       WHEN reservation_code LIKE '%-IDA' THEN SUBSTRING(reservation_code, 1, LENGTH(reservation_code) - 4)
                       WHEN reservation_code LIKE '%-VUELTA' THEN SUBSTRING(reservation_code, 1, LENGTH(reservation_code) - 7)
                       ELSE reservation_code
                   END, CONCAT('UUID:', CAST(id AS VARCHAR)))
           )
           SELECT COALESCE(SUM(income.amount), 0)
           FROM (
               SELECT COALESCE(approved_payment_amount,
                   CASE WHEN amount_is_group_total = true THEN 0 ELSE COALESCE(amount, 0) END
                   + COALESCE(extra_amount, 0)) AS amount
               FROM reservations
               WHERE payment_confirmed_at >= :start AND payment_confirmed_at < :end
                 AND UPPER(COALESCE(status, '')) NOT IN ('CANCELLED', 'CANCELED', 'REJECTED', 'EXPIRED')
               UNION ALL
               SELECT amount FROM legacy_group_totals WHERE confirmed_at >= :start
           ) income
           """, nativeQuery = true)
    BigDecimal sumConfirmedIncomeBetween(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("SELECT COUNT(r) FROM Reservation r " +
           "WHERE r.paymentConfirmedAt >= :start AND r.paymentConfirmedAt < :end " +
           "AND UPPER(COALESCE(r.status, '')) NOT IN ('CANCELLED', 'CANCELED', 'REJECTED', 'EXPIRED') " +
           "AND (r.reservationCode IS NULL OR r.reservationCode NOT LIKE '%-VUELTA')")
    long countConfirmedIncomeBetween(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    // 💡 NUEVO MÉTODO FILTRADO: Para limpiar la grilla de vueltas abiertas en el controlador web
    @Query("""
           SELECT r FROM Reservation r
           WHERE (r.travelDate = :fechaCentinela
                  OR (r.travelDate IS NULL
                      AND r.travelStatus = com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN))
           AND r.driver IS NULL
           AND r.status <> 'CANCELLED'
           """)
    List<Reservation> findVueltasAbiertasActive(@Param("fechaCentinela") LocalDate fechaCentinela);

    @Query("""
           SELECT ret FROM Reservation ret
           WHERE ret.travelDate = :date
           AND ret.status <> 'CANCELLED'
           AND ret.reservationCode LIKE '%-VUELTA'
           AND EXISTS (
               SELECT outbound.id FROM Reservation outbound
               WHERE outbound.reservationCode = CONCAT(SUBSTRING(ret.reservationCode, 1, LENGTH(ret.reservationCode) - 7), '-IDA')
               AND outbound.travelStatus = :travelStatus
           )
           """)
    List<Reservation> findScheduledReturnsWithRealizedOutbound(
            @Param("date") LocalDate date,
            @Param("travelStatus") TravelStatus travelStatus);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.returnDate = :date
           AND r.travelStatus = :travelStatus
           AND r.status <> 'CANCELLED'
           """)
    List<Reservation> findRealizedOutboundReservationsWithReturnDate(
            @Param("date") LocalDate date,
            @Param("travelStatus") TravelStatus travelStatus);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.passenger.phone = :phone
           AND r.travelDate = :date
           AND r.status <> 'CANCELLED'
           AND r.reservationCode LIKE '%-VUELTA'
           ORDER BY r.createdAt DESC
           """)
    List<Reservation> findActiveReturnReservationsByPassengerPhoneAndDate(
            @Param("phone") String phone,
            @Param("date") LocalDate date);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.passenger.phone = :phone
           AND r.returnDate = :date
           AND r.travelStatus = :travelStatus
           AND r.status <> 'CANCELLED'
           ORDER BY r.createdAt DESC
           """)
    List<Reservation> findRealizedOutboundReservationsByPassengerPhoneAndReturnDate(
            @Param("phone") String phone,
            @Param("date") LocalDate date,
            @Param("travelStatus") TravelStatus travelStatus);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.driver.id = :driverId
           AND r.travelDate BETWEEN :startDate AND :endDate
           AND r.status <> 'CANCELLED'
           ORDER BY r.travelDate ASC, r.departureSchedule ASC
           """)
    List<Reservation> findByDriverIdAndTravelDateBetween(
            @Param("driverId") UUID driverId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.driver.id = :driverId
           AND (r.status IS NULL OR r.status <> 'CANCELLED')
           ORDER BY r.travelDate ASC, r.routeSequence ASC NULLS LAST,
                    r.departureSchedule ASC
           """)
    List<Reservation> findAllAssignedByDriverId(@Param("driverId") UUID driverId);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.driver.id = :driverId
           AND r.travelDate = :travelDate
           AND r.status = 'CONFIRMED'
           AND r.travelStatus <> com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN
           ORDER BY r.routeSequence ASC NULLS LAST
           """)
    List<Reservation> findByDriverIdAndTravelDateOrderByRouteSequenceAsc(
            @Param("driverId") UUID driverId, @Param("travelDate") LocalDate travelDate);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.driver.id = :driverId
             AND r.travelDate = :travelDate
             AND r.departureSchedule = :schedule
             AND r.routeDirection = :direction
             AND r.status = 'CONFIRMED'
             AND r.travelStatus <> com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN
           ORDER BY r.routeSequence ASC NULLS LAST
           """)
    List<Reservation> findByDriverAndRouteScope(
            @Param("driverId") UUID driverId,
            @Param("travelDate") LocalDate travelDate,
            @Param("schedule") String schedule,
            @Param("direction") String direction);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.driver.id = :driverId
           AND r.status = 'CONFIRMED'
           AND r.travelStatus <> com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.OPEN_RETURN
           AND (
               r.travelDate = :effectiveDate
               OR (r.reservationCode LIKE '%-VUELTA'
                   AND r.returnDate IS NOT NULL
                   AND r.returnDate = :effectiveDate)
           )
           ORDER BY r.routeSequence ASC NULLS LAST
           """)
    List<Reservation> findRouteByEffectiveDate(
            @Param("driverId") UUID driverId,
            @Param("effectiveDate") LocalDate effectiveDate);

    @Query("""
           SELECT r FROM Reservation r
           WHERE r.driver.id = :driverId
             AND r.routeSequence = :sequence
             AND r.routeDirection = :direction
             AND (r.travelDate = :effectiveDate
                  OR (r.returnDate = :effectiveDate AND r.reservationCode LIKE '%-VUELTA'))
             AND r.status = 'CONFIRMED'
             AND r.travelStatus NOT IN (
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.CANCELED,
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.COMPLETED,
                 com.lunaris.ansenuza.domain.model.Reservation.TravelStatus.NO_SHOW)
           """)
    List<Reservation> findNextRoutePassenger(
            @Param("driverId") UUID driverId,
            @Param("effectiveDate") LocalDate effectiveDate,
            @Param("direction") String direction,
            @Param("sequence") int sequence);
}
