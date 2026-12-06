package com.lunaris.ansenuza.infrastructure.whatsapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Instant;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import com.lunaris.ansenuza.application.conversation.IncomingMessage;
import com.lunaris.ansenuza.application.conversation.WhatsAppDeliveryStatus;

class WhatsAppWebhookParserTest {

    @Test
    void parsesViewRouteQuickReplyPayload() {
        IncomingMessage message = firstMessage(Map.of(
                "id", "wamid.123",
                "from", "5493512282251",
                "type", "interactive",
                "interactive", Map.of(
                        "type", "button_reply",
                        "button_reply", Map.of(
                                "id", "VIEW_ROUTE",
                                "title", "🗺️ Ver Ruta"))));

        assertEquals(IncomingMessage.MessageType.INTERACTIVE, message.type());
        assertEquals("wamid.123", message.messageId());
        assertEquals("VIEW_ROUTE", message.body());
    }

    private final WhatsAppWebhookParser parser = new WhatsAppWebhookParser();

    @Test
    void parsesSharedLocationAndBuildsDriverMapsLink() {
        IncomingMessage message = firstMessage(Map.of(
                "from", "5493512282251",
                "type", "location",
                "location", Map.of(
                        "latitude", -31.4201,
                        "longitude", -64.1888)));

        assertEquals(IncomingMessage.MessageType.LOCATION, message.type());
        assertEquals("543512282251", message.from());
        assertEquals(-31.4201, message.latitude());
        assertEquals(-64.1888, message.longitude());
        assertEquals("https://maps.google.com/?q=-31.4201,-64.1888", message.pickupAddress());
    }

    @Test
    void preservesTypedStreetAndNumberAsPickupAddress() {
        IncomingMessage message = firstMessage(Map.of(
                "from", "543512282251",
                "type", "text",
                "text", Map.of("body", "  Av. San Martín 450  ")));

        assertEquals(IncomingMessage.MessageType.TEXT, message.type());
        assertEquals("Av. San Martín 450", message.pickupAddress());
    }

    @Test
    void parsesInteractiveListReplyBoardingPayload() {
        IncomingMessage message = firstMessage(Map.of(
                "from", "5493512282251",
                "type", "interactive",
                "interactive", Map.of(
                        "type", "list_reply",
                        "list_reply", Map.of(
                                "id", "ONBOARD_5ca1ab1e-6806-4a50-94e3-3785b4bf5b68",
                                "title", "Pasajero a bordo"))));

        assertEquals(IncomingMessage.MessageType.INTERACTIVE, message.type());
        assertEquals(
                "ONBOARD_5ca1ab1e-6806-4a50-94e3-3785b4bf5b68",
                message.body());
    }

    @Test
    void parsesInteractiveButtonReplyBoardingPayload() {
        IncomingMessage message = firstMessage(Map.of(
                "from", "543512282251",
                "type", "interactive",
                "interactive", Map.of(
                        "type", "button_reply",
                        "button_reply", Map.of(
                                "id", "BOARD_ID_5ca1ab1e-6806-4a50-94e3-3785b4bf5b68",
                                "title", "Confirmar"))));

        assertEquals(IncomingMessage.MessageType.INTERACTIVE, message.type());
        assertEquals(
                "BOARD_ID_5ca1ab1e-6806-4a50-94e3-3785b4bf5b68",
                message.body());
    }

    @Test
    void returnsEmptyBatchForMissingOrMalformedEnvelope() {
        assertEmpty(parser.parse(null));
        assertEmpty(parser.parse(Map.of()));
        assertEmpty(parser.parse(Map.of("entry", List.of())));
        assertEmpty(parser.parse(Map.of("entry", "invalid")));
        assertEmpty(parser.parse(Map.of("entry", List.of(Map.of("changes", "invalid")))));
    }

    @Test
    void skipsMalformedItemsWithoutDroppingTheRestOfTheBatch() {
        var malformedReply = Map.of("id", "broken", "from", "5493512282251", "type", "interactive",
                "interactive", Map.of("type", "button_reply", "button_reply", Map.of("title", "Sin ID")));
        var batch = parser.parse(Map.of("entry", List.of("invalid",
                Map.of("changes", List.of("invalid", Map.of("value", Map.of(
                        "messages", List.of(false, malformedReply, text("next")))))))));

        assertEquals(List.of("next"), batch.messages().stream().map(IncomingMessage::messageId).toList());
    }

    @Test
    void parsesEveryMessageAcrossEntriesAndChangesIncludingStatusOnlyChanges() {
        var batch = parser.parse(Map.of("entry", List.of(
                Map.of("changes", List.of(
                        Map.of("value", Map.of("statuses", List.of(status("outbound", "delivered")))),
                        Map.of("value", Map.of("messages", List.of(text("one"), text("two")))),
                        Map.of("value", Map.of("messages", List.of(text("three")),
                                "statuses", List.of(status("outbound", "read")))))),
                Map.of("changes", List.of(Map.of("value", Map.of("messages", List.of(text("four")))))))));

        assertEquals(List.of("one", "two", "three", "four"),
                batch.messages().stream().map(IncomingMessage::messageId).toList());
        assertEquals(List.of("delivered", "read"),
                batch.statuses().stream().map(WhatsAppDeliveryStatus::status).toList());
        assertTrue(batch.statuses().stream().allMatch(event -> event.messageId().equals("outbound")));
    }

    @Test
    void parsesFailureCodesAndKeepsStatusesWithMissingOptionalFields() {
        var failed = Map.of("id", "outbound", "status", "failed", "recipient_id", "5493512282251",
                "timestamp", "1700000000",
                "errors", List.of(false, Map.of("code", 131026, "message", "Dato del proveedor")));
        var batch = parser.parse(Map.of("entry", List.of(Map.of("changes", List.of(
                Map.of("value", Map.of("statuses", List.of(Map.of("status", "failed"),
                        failed, Map.of("id", "later", "status", "sent", "timestamp", "invalid")))))))));

        assertTrue(batch.messages().isEmpty());
        assertEquals(List.of(
                new WhatsAppDeliveryStatus("outbound", "failed", "543512282251",
                        Instant.ofEpochSecond(1700000000), List.of(131026)),
                new WhatsAppDeliveryStatus("later", "sent", null, null, List.of())), batch.statuses());
    }

    private Map<String, Object> text(String id) {
        return Map.of("id", id, "from", "5493512282251", "type", "text", "text", Map.of("body", "Hola"));
    }

    private Map<String, String> status(String id, String state) {
        return Map.of("id", id, "status", state, "recipient_id", "5493512282251");
    }

    private void assertEmpty(WhatsAppWebhookParser.Batch batch) {
        assertTrue(batch.messages().isEmpty());
        assertTrue(batch.statuses().isEmpty());
    }

    private IncomingMessage firstMessage(Map<String, Object> message) {
        var messages = parser.parse(payload(message)).messages();
        assertEquals(1, messages.size());
        return messages.getFirst();
    }

    private Map<String, Object> payload(Map<String, Object> message) {
        return Map.of("entry", List.of(Map.of(
                "changes", List.of(Map.of(
                        "value", Map.of("messages", List.of(message)))))));
    }
}
