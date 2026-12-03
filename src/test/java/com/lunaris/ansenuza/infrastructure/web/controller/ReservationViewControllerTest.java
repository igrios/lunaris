package com.lunaris.ansenuza.infrastructure.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import com.lunaris.ansenuza.application.dto.ManualReturnAddition;
import com.lunaris.ansenuza.application.usecase.AssistedReservationDraftService;
import com.lunaris.ansenuza.application.usecase.UpdateReservationUseCase;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationForm;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.lunaris.ansenuza.domain.model.Driver;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.service.PricingAndScheduleService;
import com.lunaris.ansenuza.domain.model.service.ReservationService;
import com.lunaris.ansenuza.domain.repository.DriverRepository;
import com.lunaris.ansenuza.domain.repository.LocalityRepository;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppService;
import com.lunaris.ansenuza.application.usecase.WaitingListConversionService;
import com.lunaris.ansenuza.application.usecase.WaitingListService;
import com.lunaris.ansenuza.application.usecase.WaitingListReengagementService;

class ReservationViewControllerTest {

    @Test
    void specialEntryPreselectsFreeTripAndDateWithoutDependingOnFixedFares() throws Exception {
        LocalityRepository localities = mock(LocalityRepository.class);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(formController(localities)).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/reservations/new")
                        .param("tripCategory", "SPECIAL").param("travelDate", "2030-01-02"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.view().name("reservation-form"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model().attribute("initialTripCategory", "SPECIAL"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model().attribute("initialTravelDate", LocalDate.of(2030, 1, 2)));
        org.mockito.Mockito.verifyNoInteractions(localities);
    }

    @Test
    void sessionLinkPreloadsSpecialFormAndPassengerFromDatabase() throws Exception {
        var monitor = mock(com.lunaris.ansenuza.application.usecase.BotMonitorService.class);
        var passengers = mock(PassengerRepository.class);
        var localities = mock(LocalityRepository.class);
        var session = com.lunaris.ansenuza.domain.model.ConversationSession.builder()
                .id(42L).phoneNumber("5493511234567").passengerName("Ana Pérez")
                .tripCategory(com.lunaris.ansenuza.domain.model.TripCategory.SPECIAL)
                .originCustom("Suardi").destinationCustom("Alta Gracia")
                .travelDate(LocalDate.of(2030, 1, 2)).passengerCount(4)
                .customPrice(new java.math.BigDecimal("83000.01")).build();
        when(monitor.session(42L)).thenReturn(session);
        when(passengers.findFirstByPhone(session.getPhoneNumber())).thenReturn(Optional.of(
                Passenger.builder().firstName("Ana").lastName("Pérez").cuil("27123456789").build()));
        var controller = new ReservationViewController(monitor, mock(com.lunaris.ansenuza.application.usecase.AssistedReservationDraftService.class), passengers, localities,
                mock(ReservationService.class), mock(ReservationRepository.class),
                mock(PricingAndScheduleService.class), mock(DriverRepository.class), mock(WhatsAppService.class),
                mock(WaitingListService.class), mock(WaitingListConversionService.class),
                mock(WaitingListReengagementService.class),
                mock(com.lunaris.ansenuza.application.usecase.NewsBannerService.class),
                mock(com.lunaris.ansenuza.application.usecase.UpdateReservationUseCase.class));
        var model = new org.springframework.ui.ExtendedModelMap();
        assertEquals("reservation-form", controller.newReservation(
                null, 42L, null, null, model));
        var form = (com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationForm)
                model.get("reservation");
        assertEquals("SPECIAL", model.get("initialTripCategory"));
        assertEquals("Ana", form.getFirstName());
        assertEquals("Pérez", form.getLastName());
        assertEquals(session.getPhoneNumber(), form.getPhone());
        assertEquals("Suardi", form.getOriginCustom());
        assertEquals("Alta Gracia", form.getDestinationCustom());
        assertEquals(session.getTravelDate(), form.getTravelDate());
        assertEquals(4, form.getPassengerCount());
        assertEquals(session.getCustomPrice(), form.getCustomPrice());
        org.assertj.core.api.Assertions.assertThat(form.isCustomPriceIsTotal()).isTrue();
        assertEquals(com.lunaris.ansenuza.domain.model.PaymentStatus.PENDING, form.getPaymentStatus());
        org.mockito.Mockito.verifyNoInteractions(localities);
        when(passengers.findFirstByPhone(session.getPhoneNumber())).thenReturn(Optional.empty());
        controller.newReservation(null, 42L, null, null, model);
        form = (com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationForm) model.get("reservation");
        assertEquals("Ana", form.getFirstName());
        assertEquals("Pérez", form.getLastName());
    }

    @Test
    void standardEntryKeepsRegularMode() throws Exception {
        LocalityRepository localities = mock(LocalityRepository.class);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(formController(localities)).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/reservations/new"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.model().attribute("initialTripCategory", "REGULAR"));
        verify(localities).findAllWithActiveFare();
    }

    @Test
    void manualEditRendersAdditionThenShowsExistingReturnAndPostsOnlyItsFields() throws Exception {
        var drafts = mock(AssistedReservationDraftService.class);
        var update = mock(UpdateReservationUseCase.class);
        var id = UUID.randomUUID();
        String phone = "5493511234567";
        var date = LocalDate.of(2030, 1, 2);
        var root = Reservation.builder().id(id).travelDate(date).pickupLocality("Morteros")
                .destination("Córdoba").build();
        var form = new CreateReservationForm();
        form.setReservationId(id);
        form.setTravelDate(date);
        form.setPhone(phone);
        when(drafts.prefill(phone)).thenReturn(new AssistedReservationDraftService.Prefill(form, null, null));
        when(update.getPanelState(id)).thenReturn(new UpdateReservationUseCase.PanelState(root, root, List.of(),
                7, false, true, BigDecimal.TEN, BigDecimal.ZERO, List.of()));
        when(update.regularScheduleBlocks("Córdoba")).thenReturn(List.of("14:00", "17:30"));

        var templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        templates.setTemplateMode("HTML");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templates);
        var resolver = new ThymeleafViewResolver();
        resolver.setTemplateEngine(engine);
        var mvc = MockMvcBuilders.standaloneSetup(formController(mock(LocalityRepository.class), drafts, update))
                .setViewResolvers(resolver).build();
        String action = "/reservations/" + id + "/regreso-manual";
        mvc.perform(get("/reservations/new").param("chatPhone", phone))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Agregar regreso")))
                .andExpect(content().string(containsString(action)))
                .andExpect(content().string(containsString("value=\"14:00\"")));
        mvc.perform(post(action).principal(() -> "operador").param("chatPhone", phone)
                        .param("operationId", "manual-return").param("expectedRevision", "7")
                        .param("returnDate", "2030-01-03").param("returnTime", "14:00")
                        .param("returnAmount", "60.25").param("returnNotes", "Terminal"))
                .andExpect(redirectedUrl("/reservations/new?chatPhone=" + phone));
        verify(update).addManualReturn(id, new ManualReturnAddition(7, "manual-return", date.plusDays(1),
                "14:00", new BigDecimal("60.25"), "Terminal"), "operador");

        var returning = Reservation.builder().reservationCode("PRUEBA-VUELTA").travelDate(date.plusDays(1))
                .departureSchedule("14:00").pickupLocality("Córdoba").destination("Morteros").build();
        when(update.getPanelState(id)).thenReturn(new UpdateReservationUseCase.PanelState(root, root, List.of(returning),
                8, false, true, BigDecimal.TEN, BigDecimal.ZERO, List.of()));
        mvc.perform(get("/reservations/new").param("chatPhone", phone))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("PRUEBA-VUELTA")))
                .andExpect(content().string(not(containsString(action))));
    }

    private ReservationViewController formController(LocalityRepository localities) {
        return formController(localities, mock(AssistedReservationDraftService.class), mock(UpdateReservationUseCase.class));
    }

    private ReservationViewController formController(LocalityRepository localities,
            AssistedReservationDraftService drafts, UpdateReservationUseCase update) {
        return new ReservationViewController(mock(com.lunaris.ansenuza.application.usecase.BotMonitorService.class), drafts, mock(PassengerRepository.class), localities,
                mock(ReservationService.class), mock(ReservationRepository.class),
                mock(PricingAndScheduleService.class), mock(DriverRepository.class), mock(WhatsAppService.class),
                mock(WaitingListService.class), mock(WaitingListConversionService.class),
                mock(WaitingListReengagementService.class),
                mock(com.lunaris.ansenuza.application.usecase.NewsBannerService.class),
                update);
    }

    @Test
    void confirmingOpenReturnSendsWhatsAppConfirmation() {
        ReservationRepository reservations = mock(ReservationRepository.class);
        DriverRepository drivers = mock(DriverRepository.class);
        WhatsAppService whatsApp = mock(WhatsAppService.class);
        ReservationService reservationService = mock(ReservationService.class);
        ReservationViewController controller = new ReservationViewController(mock(com.lunaris.ansenuza.application.usecase.BotMonitorService.class), mock(com.lunaris.ansenuza.application.usecase.AssistedReservationDraftService.class),
                mock(PassengerRepository.class),
                mock(LocalityRepository.class),
                reservationService,
                reservations,
                mock(PricingAndScheduleService.class),
                drivers,
                whatsApp,
                mock(WaitingListService.class),
                mock(WaitingListConversionService.class),
                mock(WaitingListReengagementService.class),
                mock(com.lunaris.ansenuza.application.usecase.NewsBannerService.class),
                mock(com.lunaris.ansenuza.application.usecase.UpdateReservationUseCase.class));
        UUID reservationId = UUID.randomUUID();
        UUID driverId = UUID.randomUUID();
        LocalDate confirmedDate = LocalDate.of(2026, 8, 5);
        Driver driver = new Driver();
        driver.setId(driverId);
        driver.setFullName("Juan Chofer");
        Reservation openReturn = Reservation.builder()
                .id(reservationId)
                .passenger(Passenger.builder()
                        .firstName("Ana")
                        .phone("5493511111111")
                        .build())
                .travelDate(LocalDate.of(2099, 12, 31))
                .reservationCode("MOR-COR-001-VUELTA")
                .passengerCount(1)
                .build();
        when(reservations.findById(reservationId)).thenReturn(Optional.of(openReturn));
        when(drivers.findById(driverId)).thenReturn(Optional.of(driver));
        when(reservations.saveAndFlush(openReturn)).thenReturn(openReturn);

        when(reservationService.scheduleOpenReturn(eq(reservationId), any(), eq("Terminal"), eq(driver)))
                .thenAnswer(invocation -> {
                    openReturn.setTravelDate(confirmedDate);
                    openReturn.setDepartureSchedule("08:30 AM");
                    return openReturn;
                });
        controller.updateFromPanel(
                reservationId,
                confirmedDate,
                null,
                "08:30",
                "Salida por Terminal",
                "Terminal",
                driverId,
                "CONFIRMED",
                "ONBOARD",
                1,
                "vueltas");

        var requestCaptor = ArgumentCaptor.forClass(
                com.lunaris.ansenuza.infrastructure.web.dto.reservation.ScheduleOpenReturnRequest.class);
        verify(reservationService).scheduleOpenReturn(eq(reservationId), requestCaptor.capture(), eq("Terminal"), eq(driver));
        assertEquals("08:30", requestCaptor.getValue().returnCustomTime());
        assertEquals("Salida por Terminal", requestCaptor.getValue().returnScheduleDescription());
        verify(whatsApp).sendMessage(
                eq("5493511111111"),
                contains("Tu vuelta quedó confirmada para el " + confirmedDate));
        ArgumentCaptor<Reservation> updateCaptor =
                ArgumentCaptor.forClass(Reservation.class);
        verify(reservationService).updateReservation(
                eq(reservationId), updateCaptor.capture(), eq("ADMIN_PANEL"));
        assertEquals(
                Reservation.TravelStatus.ONBOARD,
                updateCaptor.getValue().getTravelStatus());
    }

    @Test
    void normalizesStandardOpenReturnShiftFormats() {
        assertEquals("03:00 AM", ReservationViewController.normalizeDepartureSchedule("03:00"));
        assertEquals("08:00 AM", ReservationViewController.normalizeDepartureSchedule("08:00 AM"));
        assertEquals("18:00 PM", ReservationViewController.normalizeDepartureSchedule("18:00"));
    }
}
