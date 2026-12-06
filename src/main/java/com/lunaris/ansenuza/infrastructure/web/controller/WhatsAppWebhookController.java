package com.lunaris.ansenuza.infrastructure.web.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.lunaris.ansenuza.application.conversation.ConversationOrchestrator;
import com.lunaris.ansenuza.application.conversation.IncomingMessage;
import com.lunaris.ansenuza.application.conversation.WhatsAppDeliveryStatus;
import com.lunaris.ansenuza.application.usecase.ProcessPaymentReceiptUseCase;
import com.lunaris.ansenuza.application.usecase.WhatsAppWebhookInboxService;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppWebhookParser;
import com.lunaris.ansenuza.infrastructure.whatsapp.WhatsAppMessageDispatcher;
import lombok.extern.slf4j.Slf4j;

/**
 * Adaptador de entrada HTTP del webhook de WhatsApp Cloud API.
 *
 * <p>Responsabilidad única: verificar el handshake, parsear el lote crudo, despachar los mensajes
 * entrantes y publicar los estados de envíos salientes.
 */
@RestController
@RequestMapping("/whatsapp")
@Slf4j
public class WhatsAppWebhookController {

    private final WhatsAppWebhookParser webhookParser;
    private final ConversationOrchestrator conversationOrchestrator;
    private final ProcessPaymentReceiptUseCase processPaymentReceiptUseCase;
    private final WhatsAppMessageDispatcher messageDispatcher;
    private final WhatsAppWebhookInboxService inboxService;
    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final String verifyToken;
    private final String appSecret;
    private final com.lunaris.ansenuza.application.port.ChatbotTelemetryPort telemetry;
    private final org.springframework.context.ApplicationEventPublisher events;

    @org.springframework.beans.factory.annotation.Autowired
    public WhatsAppWebhookController(
            WhatsAppWebhookParser webhookParser,
            ConversationOrchestrator conversationOrchestrator,
            ProcessPaymentReceiptUseCase processPaymentReceiptUseCase,
            WhatsAppMessageDispatcher messageDispatcher,
            WhatsAppWebhookInboxService inboxService,
            ObjectMapper objectMapper,
            Environment environment,
            @Value("${whatsapp.verify-token:}") String verifyToken,
            @Value("${whatsapp.app-secret:}") String appSecret,
            com.lunaris.ansenuza.application.port.ChatbotTelemetryPort telemetry,
            org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
        this.webhookParser = webhookParser;
        this.conversationOrchestrator = conversationOrchestrator;
        this.processPaymentReceiptUseCase = processPaymentReceiptUseCase;
        this.messageDispatcher = messageDispatcher;
        this.inboxService = inboxService;
        this.objectMapper = objectMapper;
        this.environment = environment;
        this.verifyToken = verifyToken;
        this.appSecret = appSecret;
        this.telemetry = telemetry;
    }

    public WhatsAppWebhookController(WhatsAppWebhookParser parser, ConversationOrchestrator orchestrator,
            ProcessPaymentReceiptUseCase receipts, WhatsAppMessageDispatcher dispatcher,
            WhatsAppWebhookInboxService inbox, ObjectMapper mapper, Environment environment,
            String verifyToken, String appSecret) {
        this(parser, orchestrator, receipts, dispatcher, inbox, mapper, environment, verifyToken, appSecret,
                com.lunaris.ansenuza.application.port.ChatbotTelemetryPort.NOOP, event -> {});
    }

    public WhatsAppWebhookController(WhatsAppWebhookParser parser, ConversationOrchestrator orchestrator,
            ProcessPaymentReceiptUseCase receipts, WhatsAppMessageDispatcher dispatcher,
            WhatsAppWebhookInboxService inbox, ObjectMapper mapper, Environment environment,
            String verifyToken, String appSecret, com.lunaris.ansenuza.application.port.ChatbotTelemetryPort telemetry) {
        this(parser, orchestrator, receipts, dispatcher, inbox, mapper, environment, verifyToken, appSecret,
                telemetry, event -> {});
    }

    @jakarta.annotation.PostConstruct
    void validateProductionConfiguration() {
        if (environment.acceptsProfiles(Profiles.of("prod", "production"))
                && (appSecret == null || appSecret.isBlank())) {
            log.warn("WHATSAPP_APP_SECRET no está configurada en producción; "
                    + "los webhooks entrantes serán rechazados hasta configurarla.");
        }
    }

    @GetMapping("/webhook")
    public ResponseEntity<String> verify(@RequestParam("hub.mode") String mode,
            @RequestParam("hub.verify_token") String verifyToken,
            @RequestParam("hub.challenge") String challenge) {
        if (!this.verifyToken.isBlank() && MessageDigest.isEqual(
                this.verifyToken.getBytes(StandardCharsets.UTF_8),
                verifyToken.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.ok(challenge);
        }
        return ResponseEntity.badRequest().build();
    }

    @PostMapping("/webhook")
    public ResponseEntity<Void> receive(
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
            @RequestBody byte[] rawPayload) {
        if (!isValidSignature(rawPayload, signature)) {
            log.warn("Webhook de WhatsApp rechazado por firma ausente o inválida.");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        try {
            Map<String, Object> payload = objectMapper.readValue(
                    rawPayload, new TypeReference<>() {});
            var batch = webhookParser.parse(payload);
            batch.messages().forEach(this::dispatchMessage);
            batch.statuses().forEach(this::publishDeliveryStatus);
        } catch (Exception exception) {
            log.error("No se pudo interpretar el lote de WhatsApp ({})", exception.getClass().getSimpleName());
        }
        return ResponseEntity.ok().build();
    }

    private void dispatchMessage(IncomingMessage message) {
        if (message.messageId() == null || message.messageId().isBlank()
                || message.from() == null || message.from().isBlank()) {
            log.warn("Mensaje de WhatsApp descartado por identificación incompleta.");
            return;
        }
        try {
            if (!inboxService.claim(message.messageId())) {
                log.debug("Mensaje duplicado de WhatsApp ignorado.");
                return;
            }
            messageDispatcher.dispatch(message.from(), () -> {
                events.publishEvent(new com.lunaris.ansenuza.domain.model.PassengerMessageReceived(message.from()));
                IncomingMessage tracked = message.withTelemetry(
                        telemetry.begin(message.from(), message.messageId(), false));
                if (message.isImageWithMedia()) {
                    processPaymentReceiptUseCase.execute(message.from(), message.mediaId());
                } else if (message.body() != null) {
                    conversationOrchestrator.process(tracked);
                } else {
                    tracked.telemetry().emit(
                            com.lunaris.ansenuza.application.telemetry.ChatbotEventType.INPUT_REJECTED,
                            null, com.lunaris.ansenuza.application.telemetry.ChatbotReason.UNSUPPORTED_MESSAGE);
                }
            });
        } catch (RuntimeException exception) {
            log.error("No se pudo despachar un mensaje de WhatsApp ({})", exception.getClass().getSimpleName());
        }
    }

    private void publishDeliveryStatus(WhatsAppDeliveryStatus status) {
        try {
            events.publishEvent(status);
        } catch (RuntimeException exception) {
            log.error("No se pudo publicar un estado de WhatsApp ({})", exception.getClass().getSimpleName());
        }
    }

    private boolean isValidSignature(byte[] payload, String signature) {
        if (appSecret == null || appSecret.isBlank()) {
            return false;
        }
        if (signature == null || !signature.startsWith("sha256=")) {
            return false;
        }
        try {
            byte[] supplied = HexFormat.of().parseHex(signature.substring("sha256=".length()));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(payload), supplied);
        } catch (Exception exception) {
            return false;
        }
    }
}
