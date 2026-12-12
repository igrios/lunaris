package com.lunaris.ansenuza.infrastructure.web.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import com.lunaris.ansenuza.domain.repository.*;
import com.lunaris.ansenuza.domain.model.service.*;
import com.lunaris.ansenuza.application.usecase.*;
import com.lunaris.ansenuza.infrastructure.config.*;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppService;
import com.lunaris.ansenuza.application.port.ReceiptStoragePort;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import java.util.List;

@WebMvcTest({ChatInboxController.class, BotMonitorController.class, AssistedReservationDraftController.class})
@Import({SecurityConfig.class, PassengerBearerAuthenticationFilter.class})
class BotMonitorWebTest {
    @MockitoBean com.lunaris.ansenuza.application.usecase.CreateManualReservationUseCase createManualReservation;
    @Autowired MockMvc mvc;
    @MockitoBean AssistedReservationDraftService drafts;
    @MockitoBean ConversationSessionRepository sessions;
    @MockitoBean PassengerRepository passengers;
    @MockitoBean ChatMessageRepository messages;
    @MockitoBean LocalityRepository localities;
    @MockitoBean WhatsAppService whatsapp;
    @MockitoBean PricingAndScheduleService pricing;
    @MockitoBean ReceiptStoragePort receipts;
    @MockitoBean OperationControlService operations;
    @MockitoBean ReservationService reservations;
    @MockitoBean BotMonitorService monitor;
    @MockitoBean ChatInboxService inbox;
    @MockitoBean SimpMessagingTemplate websocket;
    @MockitoBean AccountRepository accounts;
    @MockitoBean PassengerOtpService otp;
    @MockitoBean InquiryService inquiries;

    @Test void manualFormBindsAmountsCompanionsAndDirection() throws Exception {
        mvc.perform(post("/admin/bot/monitor/cargar-reserva-web")
                .with(csrf()).with(user("op").roles("OPERADOR"))
                .param("phone", "+54 9 351 111 2222").param("firstName", "Ana").param("lastName", "Pérez")
                .param("cuil", "27123456789").param("pickupLocality", "Morteros").param("destination", "Córdoba")
                .param("pickupAddress", "Belgrano 100").param("travelDate", "2030-01-02")
                .param("departureSchedule", "08:00").param("passengerCount", "2")
                .param("amount", "12345.67").param("discountAmount", "321.00").param("extraAmount", "450.50")
                .param("companionNames", "Juan Pérez").param("routeDirection", "IDA")
                .param("requiresInvoice", "true").param("notes", "Equipaje"))
                .andExpect(status().is3xxRedirection());
        var captor = org.mockito.ArgumentCaptor.forClass(com.lunaris.ansenuza.domain.model.Reservation.class);
        verify(createManualReservation).execute(captor.capture(), isNull());
        var reservation = captor.getValue();
        org.assertj.core.api.Assertions.assertThat(reservation.getAmount()).isEqualByComparingTo("12345.67");
        org.assertj.core.api.Assertions.assertThat(reservation.getDiscountAmount()).isEqualByComparingTo("321");
        org.assertj.core.api.Assertions.assertThat(reservation.getExtraAmount()).isEqualByComparingTo("450.50");
        org.assertj.core.api.Assertions.assertThat(reservation.getCompanionNames()).isEqualTo("Juan Pérez");
        org.assertj.core.api.Assertions.assertThat(reservation.getRouteDirection()).isEqualTo("IDA");
        org.assertj.core.api.Assertions.assertThat(reservation.getRequiresInvoice()).isTrue();
        verifyNoInteractions(pricing);
    }

    @Test void specialFormAcceptsFreeRouteWithoutFixedLocalityParameters() throws Exception {
        mvc.perform(post("/admin/bot/monitor/cargar-reserva-web")
                .with(csrf()).with(user("op").roles("OPERADOR"))
                .param("phone", "3511234567").param("firstName", "Ana").param("lastName", "Pérez")
                .param("pickupAddress", "Belgrano 100").param("travelDate", "2030-01-02")
                .param("departureSchedule", "09:30").param("passengerCount", "4")
                .param("tripCategory", "SPECIAL").param("originCustom", "De Suardi")
                .param("destinationCustom", "Alta Gracia").param("customPrice", "120000.50")
                .param("paymentStatus", "PENDING"))
                .andExpect(status().is3xxRedirection());
        var captor = org.mockito.ArgumentCaptor.forClass(com.lunaris.ansenuza.domain.model.Reservation.class);
        verify(createManualReservation).execute(captor.capture(), isNull());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().isSpecialTrip()).isTrue();
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getOriginCustom()).isEqualTo("De Suardi");
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getCustomPrice()).isEqualByComparingTo("120000.50");
        verifyNoInteractions(pricing);
    }

    @Test void rejectedSpecialReturnsToFormWithDomainError() throws Exception {
        org.mockito.Mockito.doThrow(new com.lunaris.ansenuza.domain.exception.DomainValidationException(
                "El viaje especial debe crearse con pago pendiente y sin factura."))
                .when(createManualReservation).execute(org.mockito.ArgumentMatchers.any(), isNull());
        mvc.perform(post("/admin/bot/monitor/cargar-reserva-web")
                .with(csrf()).with(user("op").roles("OPERADOR"))
                .param("phone", "3511234567").param("firstName", "Ana").param("lastName", "Pérez")
                .param("pickupAddress", "Belgrano 100").param("travelDate", "2030-01-02")
                .param("departureSchedule", "09:30").param("passengerCount", "4")
                .param("tripCategory", "SPECIAL").param("originCustom", "De Suardi")
                .param("destinationCustom", "Alta Gracia").param("customPrice", "120000.50")
                .param("paymentStatus", "PAID"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl("/reservations/new"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash().attribute(
                        "errorMessage", "El viaje especial debe crearse con pago pendiente y sin factura."));
    }

    @Test void operatorSeesUnassignedSessionWithSafeContentAndChatLink() throws Exception {
        var row = mock(ConversationSessionRepository.MonitorRow.class);
        when(row.getId()).thenReturn(1L);
        when(row.getPhoneNumber()).thenReturn("123");
        when(row.getPassengerName()).thenReturn("Ana");
        when(row.getLastMessage()).thenReturn("<script>alert(1)</script>");
        when(row.getBotPaused()).thenReturn(true);
        when(row.getManuallyPaused()).thenReturn(true);
        when(row.getConversationId()).thenReturn(57L);
        when(row.getUnreadCount()).thenReturn(3);
        when(monitor.rows(BotMonitorService.Filter.OPEN, "", 0)).thenReturn(List.of(row));
        mvc.perform(get("/admin/bot/monitor").with(user("operador-nuevo").roles("OPERADOR")))
                .andExpect(status().isOk());
        mvc.perform(get("/admin/bot/monitor/rows").with(user("operador-nuevo").roles("OPERADOR")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Muteado (Manual)")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/admin/chat?phone=123")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("&lt;script&gt;")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("data-paused=\"false\"")));
    }

    @Test void pauseAllowsOperatorRequiresCsrfAndRejectsDriver() throws Exception {
        mvc.perform(post("/admin/bot/monitor/pause").param("id", "1").param("paused", "true")
                .with(user("op").roles("OPERADOR"))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/bot/monitor/pause").param("id", "1").param("paused", "true")
                .with(csrf()).with(user("driver").roles("CHOFER"))).andExpect(status().isForbidden());
        mvc.perform(post("/admin/bot/monitor/pause").param("id", "1").param("paused", "true")
                .with(csrf()).with(user("op").roles("OPERADOR"))).andExpect(status().isNoContent());
        verify(monitor).setPaused(1L, true);
    }
    @Test void specialRequestDetailsAndPrefillLinkRenderInFullAndLiveViews() throws Exception {
        var row = mock(ConversationSessionRepository.MonitorRow.class);
        when(row.getId()).thenReturn(42L);
        when(row.getPhoneNumber()).thenReturn("5493511234567");
        when(row.getPassengerName()).thenReturn("Ana Pérez");
        when(row.getTripCategory()).thenReturn("SPECIAL");
        when(row.getOriginCustom()).thenReturn("Suardi <script>");
        when(row.getDestinationCustom()).thenReturn("Alta Gracia");
        when(row.getTravelDate()).thenReturn(java.time.LocalDate.of(2030, 1, 2));
        when(row.getPassengerCount()).thenReturn(4);
        when(row.getCustomPrice()).thenReturn(new java.math.BigDecimal("83000.01"));
        when(monitor.rows(BotMonitorService.Filter.OPEN, "", 0)).thenReturn(List.of(row));
        for (String url : List.of("/admin/bot/monitor", "/admin/bot/monitor/rows")) {
            mvc.perform(get(url).with(user("op").roles("OPERADOR")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("Viaje Especial (Libre / Personalizado)")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("Suardi &lt;script&gt;")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("Alta Gracia")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("02/01/2030")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("83.000,01")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("/reservations/new?sessionId=42")));
        }
    }

    @Test void operatorCanCaptureStructuredSpecialDetails() throws Exception {
        mvc.perform(post("/admin/bot/monitor/special-trip").with(csrf()).with(user("op").roles("OPERADOR"))
                .param("id", "42").param("originCustom", "Suardi").param("destinationCustom", "Alta Gracia")
                .param("travelDate", "2030-01-02").param("passengerCount", "4").param("customPrice", "83000.01"))
                .andExpect(redirectedUrl("/admin/bot/monitor"));
        verify(monitor).updateSpecialTrip(42L, new BotMonitorService.SpecialTripDetails("Suardi", "Alta Gracia",
                java.time.LocalDate.of(2030, 1, 2), 4, new java.math.BigDecimal("83000.01")));
        mvc.perform(post("/admin/bot/monitor/special-trip").with(csrf()).with(user("driver").roles("CHOFER"))
                .param("id", "42")).andExpect(status().isForbidden());
    }

    @Test void draftAcceptsMissingNameDateAndScheduleAndKeepsAddress() throws Exception {
        mvc.perform(post("/reservations/draft").with(csrf()).with(user("op").roles("OPERADOR"))
                .param("sourcePhone", "5493511234567").param("phone", "5493511234567")
                .param("pickupAddress", "Belgrano 450").param("notes", "Portón azul")
                .param("returnToChat", "true"))
                .andExpect(redirectedUrl("/admin/chat/5493511234567"));
        var form = org.mockito.ArgumentCaptor.forClass(
                com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationForm.class);
        verify(drafts).save(eq("5493511234567"), form.capture());
        org.assertj.core.api.Assertions.assertThat(form.getValue().getPickupAddress()).isEqualTo("Belgrano 450");
        org.assertj.core.api.Assertions.assertThat(form.getValue().getFirstName()).isNull();
        org.assertj.core.api.Assertions.assertThat(form.getValue().getTravelDate()).isNull();
        verifyNoInteractions(createManualReservation);
        mvc.perform(post("/reservations/draft").with(csrf()).with(user("driver").roles("CHOFER"))
                .param("sourcePhone", "5493511234567")).andExpect(status().isForbidden());
    }
    @Test void assistedEditBindsIdentityCategoryAndExplicitPayment() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        mvc.perform(post("/admin/bot/monitor/cargar-reserva").with(csrf()).with(user("op").roles("OPERADOR"))
                .param("reservationId", id).param("tripCategory", "REGULAR")
                .param("phone", "543511234567").param("firstName", "Ana").param("lastName", "Pérez")
                .param("pickupLocality", "Morteros").param("destination", "Córdoba")
                .param("travelDate", "2030-01-02").param("passengerCount", "2").param("departureSchedule", "08:00")
                .param("paymentVerified", "true"))
                .andExpect(status().is3xxRedirection());
        var captor = org.mockito.ArgumentCaptor.forClass(com.lunaris.ansenuza.domain.model.Reservation.class);
        verify(createManualReservation).execute(captor.capture(), isNull());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getId()).isEqualTo(java.util.UUID.fromString(id));
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getTripCategory()).isEqualTo(com.lunaris.ansenuza.domain.model.TripCategory.REGULAR);
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getPaymentVerified()).isTrue();
        verifyNoInteractions(messages);
    }

    @Test void inboxRequiresCsrfAndOperationalRole() throws Exception {
        String base = "/admin/bot/monitor/conversations/7/";
        when(inbox.resolve(7L, 9L, "op")).thenReturn(true);
        for (String action : List.of("read", "resolve", "reopen")) {
            mvc.perform(post(base + action).with(user("op").roles("OPERADOR")).param("seen", "9"))
                    .andExpect(status().isForbidden());
            for (String role : List.of("CHOFER", "FACTURACION")) {
                mvc.perform(post(base + action).with(user("otro").roles(role)).with(csrf()).param("seen", "9"))
                        .andExpect(status().isForbidden());
            }
            for (String role : List.of("ADMIN", "OPERADOR")) {
                mvc.perform(post(base + action).with(user("op").roles(role)).with(csrf()).param("seen", "9"))
                        .andExpect(status().isNoContent());
            }
        }
        mvc.perform(post(base + "resolve").with(user("op").roles("OPERADOR")).with(csrf()).param("seen", "8"))
                .andExpect(status().isConflict());
        verify(inbox, times(2)).read(7L, 9L);
        verify(inbox, times(2)).reopen(7L);
    }

    @Test void historyWithoutSessionCanBeReopenedAndHasAssistedChat() throws Exception {
        var row = mock(ConversationSessionRepository.MonitorRow.class);
        when(row.getPhoneNumber()).thenReturn("5493511234567");
        when(row.getId()).thenReturn(null);
        when(row.getConversationId()).thenReturn(91L);
        when(row.getStatus()).thenReturn("RESOLVED");
        when(row.getLastMessageAt()).thenReturn(java.time.LocalDateTime.of(2026, 10, 2, 13, 45));
        when(monitor.rows(BotMonitorService.Filter.RESOLVED, "Ana", 1)).thenReturn(List.of(row));
        mvc.perform(get("/admin/bot/monitor/rows").with(user("op").roles("OPERADOR"))
                .param("filter", "RESOLVED").param("q", "Ana").param("page", "1"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Reabrir")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("02/10/2026 13:45")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/admin/chat/5493511234567#formReservaManual")));
    }
}
