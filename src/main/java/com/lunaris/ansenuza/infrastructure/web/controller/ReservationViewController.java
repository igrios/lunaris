package com.lunaris.ansenuza.infrastructure.web.controller;

import java.time.LocalDate;
import java.security.Principal;
import com.lunaris.ansenuza.application.dto.ManualReturnAddition;
import com.lunaris.ansenuza.application.usecase.UpdateReservationUseCase;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.exception.ReservationNotFoundException;
import com.lunaris.ansenuza.domain.exception.ReservationUpdateConflictException;
import com.lunaris.ansenuza.shared.ArgentinaTime;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.ModelAttribute;
import com.lunaris.ansenuza.application.usecase.BotMonitorService;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import com.lunaris.ansenuza.application.usecase.WaitingListConversionService;
import com.lunaris.ansenuza.application.usecase.WaitingListService;
import com.lunaris.ansenuza.application.usecase.WaitingListReengagementService;
import com.lunaris.ansenuza.application.usecase.NewsBannerService;
import org.springframework.web.server.ResponseStatusException;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Driver;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.TripCategory;
import com.lunaris.ansenuza.domain.exception.ReservationAlreadyCompletedException;
import com.lunaris.ansenuza.domain.model.service.PricingAndScheduleService;
import com.lunaris.ansenuza.domain.model.service.ReservationService;
import com.lunaris.ansenuza.domain.repository.LocalityRepository;
import com.lunaris.ansenuza.domain.repository.DriverRepository;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationForm;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Controller
@RequestMapping("/reservations")
@RequiredArgsConstructor
@Slf4j    
public class ReservationViewController {

    private final BotMonitorService botMonitorService;
    private final com.lunaris.ansenuza.application.usecase.AssistedReservationDraftService assistedDrafts;
    private final PassengerRepository passengerRepository;
    private final LocalityRepository localityRepository;
    private final ReservationService reservationService;
    private final ReservationRepository reservationRepository;
    private final PricingAndScheduleService pricingAndScheduleService;
    private final DriverRepository driverRepository;
    private final WhatsAppService whatsAppService;
    private final WaitingListService waitingListService;
    private final WaitingListConversionService waitingListConversionService;
    private final WaitingListReengagementService waitingListReengagementService;
    private final NewsBannerService newsBannerService;
    private final UpdateReservationUseCase updateReservation;

    @GetMapping(value = "/new", params = "promo=true")
    public String newPromo(Model model) {
        var form = new CreateReservationForm();
        if (model.getAttribute("promoInput") instanceof
                com.lunaris.ansenuza.application.usecase.PromoVoucherService.Registration input) {
            form.setFirstName(input.firstName());
            form.setLastName(input.lastName());
            form.setPhone(input.phone());
            form.setCuil(input.cuil());
        }
        model.addAttribute("reservation", form);
        model.addAttribute("initialTripCategory", TripCategory.REGULAR.name());
        model.addAttribute("initialPromo", true);
        return "reservation-form";
    }

    @GetMapping(value = "/new", params = {"promo!=true", "draftId"})
    public String resumeDraft(@RequestParam String chatPhone, @RequestParam UUID draftId, Model model) {
        model.addAttribute("requestedDraftId", draftId);
        return newReservation(null, null, chatPhone, null, model);
    }

    @GetMapping(value = "/new", params = {"promo!=true", "!draftId"})
    public String newReservation(
            @RequestParam(required = false) TripCategory tripCategory,
            @RequestParam(required = false) Long sessionId,
            @RequestParam(required = false) String chatPhone,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate travelDate,
            Model model) {
        TripCategory requestedCategory = tripCategory;
        if (tripCategory == null) tripCategory = TripCategory.REGULAR;
        var form = new CreateReservationForm();
        form.setTripCategory(tripCategory);
        form.setTravelDate(travelDate);
        if (sessionId != null) {
            var session = botMonitorService.session(sessionId);
            chatPhone = session.getPhoneNumber();
            tripCategory = session.getTripCategory() == TripCategory.SPECIAL ? TripCategory.SPECIAL : TripCategory.REGULAR;
            form.setTripCategory(tripCategory);
            form.setPhone(session.getPhoneNumber());
            form.setOriginCustom(session.getOriginCustom());
            form.setDestinationCustom(session.getDestinationCustom());
            form.setCustomPrice(session.getCustomPrice());
            form.setCustomPriceIsTotal(true);
            form.setTravelDate(session.getTravelDate());
            form.setPassengerCount(session.getPassengerCount());
            form.setPickupAddress(session.getPickupAddress());
            var passenger = passengerRepository.findFirstByPhone(session.getPhoneNumber()).orElse(null);
            if (passenger != null) {
                form.setFirstName(passenger.getFirstName());
                form.setLastName(passenger.getLastName());
                form.setCuil(passenger.getCuil());
            } else if (session.getPassengerName() != null && !session.getPassengerName().isBlank()) {
                String[] name = session.getPassengerName().trim().split("\\s+", 2);
                form.setFirstName(name[0]);
                form.setLastName(name.length > 1 ? name[1] : null);
            }
        }
        if (chatPhone != null && !chatPhone.isBlank()) {
            var prefill = model.getAttribute("requestedDraftId") instanceof UUID draftId
                    ? assistedDrafts.prefill(chatPhone, draftId, null, false)
                    : model.getAttribute("editedReservationId") instanceof UUID editId
                            ? assistedDrafts.prefill(chatPhone, null, editId, false)
                            : assistedDrafts.prefill(chatPhone);
            if (prefill != null) {
                form = prefill.form();
                tripCategory = form.getTripCategory();
                model.addAttribute("sourceMessage", prefill.sourceMessage());
                model.addAttribute("detectedPhone", prefill.detectedPhone());
            }
            model.addAttribute("sourcePhone", chatPhone);
        }
        form.initializeIdentity();
        if (form.getReservationId() != null) {
            var state = updateReservation.getPanelState(form.getReservationId());
            String code = com.lunaris.ansenuza.domain.model.service.BookingInvoiceAmount.groupCode(state.primary());
            if (form.getBookingGroupCode() == null) form.setBookingGroupCode(code);
            form.validateIdentity();
            if (!form.getReservationId().equals(state.primary().getId()) || !code.equals(form.getBookingGroupCode())) {
                throw new DomainValidationException("La reserva seleccionada no coincide con el tramo principal.");
            }
            model.addAttribute("manualEdit", state);
            form.setRoundTrip(!state.returns().isEmpty());
            if (state.returns().size() == 1 && !model.containsAttribute("requestedDraftId")) {
                Reservation existingReturn = state.returns().getFirst();
                form.setReturnDate(existingReturn.getTravelDate());
                form.setReturnDepartureSchedule(existingReturn.getDepartureSchedule());
            }
            if (!state.operationalOnly() && state.returns().isEmpty()) {
                model.addAttribute("manualReturnOperation", UUID.randomUUID().toString());
                var outboundDate = state.primary().getTravelDate();
                var today = ArgentinaTime.today();
                model.addAttribute("manualReturnMinDate", outboundDate != null && outboundDate.isAfter(today)
                        ? outboundDate : today);
                if (!state.primary().isSpecialTrip()) {
                    model.addAttribute("manualReturnSchedules",
                            updateReservation.regularScheduleBlocks(state.primary().getDestination()));
                }
            }
        }
        if (requestedCategory != null) {
            tripCategory = requestedCategory;
            form.setTripCategory(requestedCategory);
        }
        model.addAttribute("reservation", form);
        model.addAttribute("initialTripCategory", tripCategory.name());
        model.addAttribute("initialTravelDate", form.getTravelDate());
        
        // 🎯 Usamos el método filtrado para traer solo los pueblos con tarifas comerciales activas
        var localidadesConTarifa = tripCategory == TripCategory.REGULAR
                ? localityRepository.findAllWithActiveFare() : List.of();
        
        model.addAttribute("origenes", localidadesConTarifa);
        model.addAttribute("destinos", localidadesConTarifa);
        
        return "reservation-form";
    }

    @PostMapping("/{id}/regreso-manual")
    public String addManualReturn(@PathVariable UUID id, @ModelAttribute ManualReturnAddition addition,
            BindingResult binding, @RequestParam String chatPhone, Principal principal, RedirectAttributes redirect) {
        try {
            if (binding.hasErrors()) {
                throw new DomainValidationException("Revisá la fecha, el horario y el importe del regreso.");
            }
            updateReservation.addManualReturn(id, addition, principal.getName());
            redirect.addFlashAttribute("successMessage", "Regreso agregado. Se conservaron los datos de la ida.");
        } catch (DomainValidationException | ReservationUpdateConflictException | ReservationNotFoundException exception) {
            redirect.addFlashAttribute("errorMessage", exception.getMessage());
        }
        redirect.addFlashAttribute("editedReservationId", id);
        redirect.addAttribute("chatPhone", chatPhone);
        return "redirect:/reservations/new";
    }

   /* @PostMapping("/new")
    public String createReservation(
            @Valid @ModelAttribute("reservation") CreateReservationForm form,
            BindingResult bindingResult,
            Model model) {

        if (bindingResult.hasErrors()) {
            var localidadesConTarifa = localityRepository.findAllWithActiveFare();
            model.addAttribute("origenes", localidadesConTarifa);
            model.addAttribute("destinos", localidadesConTarifa);
            return "reservation-form";
        }

        Passenger passenger = Passenger.builder()
                .firstName(form.getFirstName())
                .lastName(form.getLastName())
                .phone(form.getPhone())
                .cuil(form.getCuil())
                .build();

        passenger = passengerRepository.save(passenger);

        var computedAmount = pricingAndScheduleService.calculateReservationAmount(
                form.getPickupLocality(),
                form.getDestination(),
                form.getRoundTrip(),
                form.getPassengerCount() != null ? form.getPassengerCount() : 1);

        String schedule = (form.getDepartureSchedule() != null && !form.getDepartureSchedule().isBlank())
                ? form.getDepartureSchedule().trim()
                : "03:00 AM";
        if (Boolean.TRUE.equals(form.getRoundTrip()) && form.getReturnDate() == null) {
            schedule += " (Abierta)";
        }
        String notes = schedule;
        if (form.getNotes() != null && !form.getNotes().isBlank()) {
            notes += " | " + form.getNotes().trim();
        }

        Reservation reservation = Reservation.builder()
                .passenger(passenger)
                .travelDate(form.getTravelDate())
                .pickupLocality(form.getPickupLocality())
                .pickupAddress(form.getPickupAddress())
                .destination(form.getDestination())
                .roundTrip(Boolean.TRUE.equals(form.getRoundTrip()))
                .returnDate(form.getReturnDate())
                .paymentVerified(Boolean.TRUE.equals(form.getPaymentVerified()))
                .amount(computedAmount)
                .notes(notes)
                .passengerCount(form.getPassengerCount() != null ? form.getPassengerCount() : 1)
                .companionNames(form.getCompanionNames())
                .build();

        reservationService.saveReservationFlow(reservation);

        return "redirect:/agenda";
    }
 */
    // 👥 VISTA WEB: Renderiza el panel HTML de pasajeros con link directo a WhatsApp
    @GetMapping("/passengers-panel")
    public String listPassengersPanel(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate travelDate,
            @RequestParam(defaultValue = "all") String waitingListMode,
            Model model) {
        List<Passenger> todosLosPasajeros = passengerRepository.findAll();
        List<com.lunaris.ansenuza.domain.model.WaitingListEntry> waitingEntries = travelDate == null
                ? waitingListService.findAllActiveWaiting()
                : waitingListService.findWaiting(travelDate);
        model.addAttribute("pasajeros", todosLosPasajeros);
        model.addAttribute("waitingListEntries", waitingEntries);
        long waitingListCount = waitingListService.countAllActiveWaiting();
        model.addAttribute("waitingListCount", waitingListCount);
        model.addAttribute("waitingListTotal", waitingListCount);
        model.addAttribute("waitingListMode", waitingListMode);
        model.addAttribute("selectedTravelDate", travelDate);
        java.util.Map<String, String> eventLabels = new java.util.TreeMap<>();
        newsBannerService.findEventLabels().forEach((type, title) -> {
            if (type != null && !type.isBlank()) eventLabels.put(type, title);
        });
        waitingListService.findDistinctEventTypes().stream()
                .filter(type -> type != null && !type.isBlank() && !"GENERAL".equals(type))
                .forEach(type -> eventLabels.putIfAbsent(
                        type, type.replace('_', ' ')));
        model.addAttribute("eventLabels", eventLabels);
        return "passengers";
    }

    @PostMapping("/waiting-list/{id}/convert")
    public String convertWaitingListEntry(
            @PathVariable Long id,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate travelDate,
            RedirectAttributes redirectAttributes) {
        try {
            waitingListReengagementService.promote(id);
            redirectAttributes.addFlashAttribute(
                    "successMessage", "Se notificó al pasajero para confirmar y pagar por WhatsApp.");
        } catch (RuntimeException exception) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());
        }
        return passengersPanelRedirect(travelDate);
    }

    @PostMapping("/waiting-list/{id}/promote")
    public String promoteWaitingListEntryToBot(
            @PathVariable Long id,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate travelDate,
            RedirectAttributes redirectAttributes) {
        try {
            waitingListReengagementService.promote(id);
            redirectAttributes.addFlashAttribute(
                    "successMessage", "Se notificó al pasajero por WhatsApp.");
        } catch (RuntimeException exception) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());
        }
        return passengersPanelRedirect(travelDate);
    }

    @PostMapping("/waiting-list/{id}/cancel")
    public String cancelWaitingListEntry(
            @PathVariable Long id,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate travelDate,
            RedirectAttributes redirectAttributes) {
        try {
            waitingListConversionService.cancel(id);
            redirectAttributes.addFlashAttribute(
                    "successMessage", "La entrada fue cancelada.");
        } catch (RuntimeException exception) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());
        }
        return passengersPanelRedirect(travelDate);
    }

    private String passengersPanelRedirect(LocalDate travelDate) {
        return travelDate == null
                ? "redirect:/reservations/passengers-panel"
                : "redirect:/reservations/passengers-panel?travelDate=" + travelDate;
    }

    // 🗑️ BAJA DESDE EL PANEL DE ADMINISTRACIÓN (Maneja redirección dinámica por origen)
    // 🗑️ BAJA CONTROLADA PROPORCIONAL (Manejo Seguro de BigDecimal)
    @PostMapping("/delete/{id}")
    public String deleteFromPanel(
            @PathVariable(value = "id") UUID id, 
            @RequestParam(value = "source", defaultValue = "agenda") String source) {
        
        Reservation original = reservationRepository.findById(id).orElse(null);
        
        if (original != null) {
            LocalDate sentinelDate = LocalDate.of(2099, 12, 31);
            boolean isOpenReturn = original.getTravelStatus() == Reservation.TravelStatus.OPEN_RETURN
                    || original.getTravelDate() != null && original.getTravelDate().equals(sentinelDate);

            // Caso Crítico: Cancelación parcial de una butaca dentro de un grupo en Vueltas Abiertas
            if (isOpenReturn && original.getPassengerCount() != null && original.getPassengerCount() > 1 && "vueltas".equals(source)) {
                reservationService.cancelOneUnusedReturnSeat(id, "ADMIN_PANEL");
            } else {
                // Caso Ordinario: Si le queda un solo asiento o viene de la agenda general, se da de baja completa
                reservationService.cancelReservation(id, "ADMIN_PANEL");
            }
        }
        
        if ("vueltas".equals(source)) {
            return "redirect:/reservations/vueltas-abiertas";
        }
        return "redirect:/agenda";
    }

@Transactional
@PostMapping("/update/{id}")
public String updateFromPanel(
        @PathVariable(value = "id") UUID id,
        @RequestParam(value = "travelDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate travelDate,
        @RequestParam(value = "departureSchedule", required = false) String departureSchedule,
        @RequestParam(value = "returnCustomTime", required = false) String returnCustomTime,
        @RequestParam(value = "returnScheduleDescription", required = false) String returnScheduleDescription,
        @RequestParam(value = "pickupAddress", required = false) String pickupAddress,
        @RequestParam(value = "driverId", required = false) UUID driverId,
        @RequestParam(value = "status", required = false) String status,
        @RequestParam(value = "travelStatus", required = false) String rawTravelStatus,
        @RequestParam(value = "cantidadVuelven", defaultValue = "1") int cantidadVuelven,
        @RequestParam(value = "source", defaultValue = "agenda") String source) {
        
    log.info(
            "[Reservation Update] Incoming travelStatus={} for reservationId={}",
            rawTravelStatus, id);
    Reservation.TravelStatus travelStatus = parseTravelStatus(id, rawTravelStatus);
    Reservation original = reservationRepository.findById(id).orElse(null);
    
    if (original != null) {
        if ("COMPLETED".equalsIgnoreCase(original.getStatus())
                || original.getTravelStatus() == Reservation.TravelStatus.COMPLETED) {
            throw new ReservationAlreadyCompletedException();
        }
        Driver assignedDriver = driverId == null ? null : driverRepository.findById(driverId)
                .orElseThrow(() -> new IllegalArgumentException("Chofer no encontrado: " + driverId));
        LocalDate sentinelDate = LocalDate.of(2099, 12, 31);
        boolean isOpenReturn = original.getTravelStatus() == Reservation.TravelStatus.OPEN_RETURN
                || original.getTravelDate() != null && original.getTravelDate().equals(sentinelDate);
        
        if (isOpenReturn) {
            Reservation scheduledReturn = reservationService.scheduleOpenReturn(id,
                    new com.lunaris.ansenuza.infrastructure.web.dto.reservation.ScheduleOpenReturnRequest(
                            travelDate, departureSchedule, returnCustomTime, returnScheduleDescription, cantidadVuelven),
                    pickupAddress, assignedDriver);
            if (scheduledReturn.isSpecialTrip()) {
                reservationService.queueSpecialReturnNotice(scheduledReturn);
            } else {
                sendOpenReturnConfirmation(scheduledReturn);
            }
            if (travelStatus != null) {
                Reservation travelStatusUpdate = new Reservation();
                travelStatusUpdate.setTravelStatus(travelStatus);
                reservationService.updateReservation(
                        scheduledReturn.getId(), travelStatusUpdate, "ADMIN_PANEL");
            }
        } else {
            // Caso Ordinario para reservas normales de la agenda
            Reservation updateData = new Reservation();
            updateData.setTravelStatus(null);
            if (travelDate != null) updateData.setTravelDate(travelDate);
            if (pickupAddress != null) updateData.setPickupAddress(pickupAddress);
            if (status != null) {
                updateData.setStatus(status);
                if ("CONFIRMED".equals(status)) updateData.setPaymentVerified(true);
            }
            if (travelStatus != null) updateData.setTravelStatus(travelStatus);
            reservationService.updateReservation(id, updateData, "ADMIN_PANEL");
        }
    }
    
    if ("vueltas".equals(source)) {
        return "redirect:/reservations/vueltas-abiertas";
    }
    return "redirect:/agenda";
    }

    static String normalizeDepartureSchedule(String rawSchedule) {
        return ReservationService.normalizeOpenReturnSchedule(rawSchedule);
    }

    private static String resolveBookingGroupCode(Reservation reservation) {
        if (reservation.getBookingGroupCode() != null
                && !reservation.getBookingGroupCode().isBlank()) {
            return reservation.getBookingGroupCode();
        }
        String code = reservation.getReservationCode();
        return code == null ? null : code.replaceFirst("-(IDA|VUELTA)$", "");
    }

    private Reservation.TravelStatus parseTravelStatus(UUID reservationId, String rawTravelStatus) {
        if (rawTravelStatus == null || rawTravelStatus.isBlank()) {
            log.warn(
                    "[Reservation Update] Null or blank travelStatus received. "
                            + "reservationId={}, payload={}",
                    reservationId, rawTravelStatus);
            return null;
        }
        try {
            return Reservation.TravelStatus.valueOf(rawTravelStatus);
        } catch (IllegalArgumentException exception) {
            log.warn(
                    "[Reservation Update] Invalid travelStatus received. "
                            + "reservationId={}, payload={}",
                    reservationId, rawTravelStatus);
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Estado de viaje inválido: " + rawTravelStatus,
                    exception);
        }
    }

    private void sendOpenReturnConfirmation(Reservation reservation) {
        if (!reservation.permitsTripWhatsApp()) return;
        Passenger passenger = reservation.getPassenger();
        if (passenger == null || passenger.getPhone() == null || passenger.getPhone().isBlank()) {
            return;
        }
        String driverName = reservation.getDriver() != null
                ? reservation.getDriver().getFullName()
                : "a confirmar";
        whatsAppService.sendMessage(
                passenger.getPhone(),
                "✅ Tu vuelta quedó confirmada para el " + reservation.getTravelDate()
                        + ". Chofer: " + driverName + "."
                        + " Código de reserva: " + reservation.getReservationCode() + ".");
    }

    // 🛑 VISTA WEB: Muestra la pantalla de pasajes con Vuelta Abierta bajo /reservations/vueltas-abiertas
    @GetMapping("/vueltas-abiertas")
    public String listOpenReturns(Model model) {
        java.time.LocalDate fechaCentinela = java.time.LocalDate.of(2099, 12, 31);
        List<Reservation> abiertas = reservationRepository.findVueltasAbiertasActive(fechaCentinela);
        abiertas = abiertas.stream()
                .sorted(AgendaViewController.dispatchedLastComparator())
                .toList();
        model.addAttribute("vueltasAbiertas", abiertas);
        model.addAttribute("choferes", driverRepository.findByActiveTrue());
        return "vueltas-abiertas";
    }
}
