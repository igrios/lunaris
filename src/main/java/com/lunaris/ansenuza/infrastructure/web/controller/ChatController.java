package com.lunaris.ansenuza.infrastructure.web.controller;

import java.util.List;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import com.lunaris.ansenuza.domain.model.ChatMessage;
import com.lunaris.ansenuza.domain.model.Reservation; // 🚐 Importación de tu modelo de Reserva
import com.lunaris.ansenuza.domain.repository.ChatMessageRepository;
import com.lunaris.ansenuza.domain.repository.ConversationSessionRepository;
import com.lunaris.ansenuza.application.usecase.LocalityService;
import com.lunaris.ansenuza.application.usecase.TakeOverConversationUseCase;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.model.service.WhatsAppConversationWindowService;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppService;
import lombok.AllArgsConstructor;

@Controller
@RequestMapping("/admin/chat")
@AllArgsConstructor
public class ChatController {

    private final ChatMessageRepository messageRepository;
    private final ConversationSessionRepository sessionRepository;
    private final LocalityService localityService;
    private final PassengerRepository passengerRepository;
    private final WhatsAppConversationWindowService conversationWindowService;
    private final WhatsAppService whatsAppService;
    private final TakeOverConversationUseCase takeOverConversation;
    private final com.lunaris.ansenuza.application.usecase.AssistedChatService assistedChat;

    private final com.lunaris.ansenuza.application.usecase.AssistedReservationDraftService assistedDrafts;

    @PostMapping("/{phoneNumber}/takeover")
    public String takeOver(@PathVariable String phoneNumber, RedirectAttributes redirectAttributes) {
        String phone = takeOverConversation.execute(phoneNumber);
        redirectAttributes.addAttribute("phoneNumber", phone);
        return "redirect:/admin/chat/{phoneNumber}";
    }


    @GetMapping
    public String openChatByPhone(@RequestParam String phone, RedirectAttributes redirectAttributes) {
        redirectAttributes.addAttribute("phoneNumber", phone);
        return "redirect:/admin/chat/{phoneNumber}";
    }

    @GetMapping("/{phoneNumber}")
    public String openChat(@PathVariable String phoneNumber, Model model,
            @RequestParam(required = false) java.util.UUID draftId,
            @RequestParam(required = false) java.util.UUID reservationId,
            @RequestParam(defaultValue = "false") boolean fresh) {
        List<ChatMessage> historial = messageRepository.findByPhoneNumberOrderByTimestampAsc(phoneNumber);

        // 1. Datos del chat originales (Intactos para tu WebSocket actual)
        sessionRepository.findByPhoneNumber(phoneNumber)
                .ifPresent(session -> model.addAttribute("session", session));
        var prefill = assistedDrafts.prefill(phoneNumber, draftId, reservationId, fresh);
        model.addAttribute("editableTrips", assistedChat.choices(phoneNumber));
        model.addAttribute("openDrafts", assistedDrafts.openDrafts(phoneNumber));
        prefill.form().initializeIdentity();
        model.addAttribute("assistedForm", prefill.form());
        model.addAttribute("sourceMessage", prefill.sourceMessage());
        model.addAttribute("detectedPhone", prefill.detectedPhone());
        model.addAttribute("chatCanSend", assistedChat.canSend(phoneNumber));
        model.addAttribute("passenger", passengerRepository.findFirstByPhone(phoneNumber).orElse(null));
        model.addAttribute("historial", historial);
        model.addAttribute("conversationId", messageRepository.conversationId(phoneNumber).orElse(null));
        model.addAttribute("seenId", historial.stream().map(ChatMessage::getId)
                .filter(java.util.Objects::nonNull).max(Long::compareTo).orElse(null));
        model.addAttribute("phone", phoneNumber);
        model.addAttribute("chatWindowActive", conversationWindowService.isActive(phoneNumber));
        model.addAttribute("chatWindowExpiresAt",
                conversationWindowService.expirationFor(phoneNumber).orElse(null));

        // 2. Datos dinámicos para habilitar la Nueva Reserva Asistida en espejo
        model.addAttribute("localities", localityService.findAllWithActiveFare());
        model.addAttribute("reservation", new Reservation()); 

        return "admin/chat-room";
    }

    @GetMapping("/{phoneNumber}/assisted-prefill")
    @org.springframework.web.bind.annotation.ResponseBody
    public com.lunaris.ansenuza.application.usecase.AssistedReservationDraftService.Prefill assistedPrefill(
            @PathVariable String phoneNumber) {
        return assistedDrafts.prefill(phoneNumber);
    }

    @PostMapping("/{phoneNumber}/contactar")
    public String reopenConversation(@PathVariable String phoneNumber,
            RedirectAttributes redirectAttributes) {
        String phone = takeOverConversation.execute(phoneNumber);
        String passengerName = passengerRepository.findFirstByPhone(phone)
                .map(passenger -> passenger.getFirstName())
                .filter(name -> !name.isBlank())
                .orElse("Pasajero");
        whatsAppService.sendContactoPasajeroTemplate(phone, passengerName);
        redirectAttributes.addFlashAttribute("successMessage",
                "Plantilla contacto_pasajero enviada. Gestión manual activada para el operador.");
        return "redirect:/admin/chat/" + phone;
    }
}
