package com.lunaris.ansenuza.infrastructure.whatsapp;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import com.lunaris.ansenuza.application.conversation.IncomingMessage;
import com.lunaris.ansenuza.application.conversation.IncomingMessage.MessageType;
import com.lunaris.ansenuza.application.conversation.WhatsAppDeliveryStatus;

/** Traduce el lote de Meta a mensajes entrantes y estados de envíos salientes. */
@Component
public class WhatsAppWebhookParser {

    public record Batch(List<IncomingMessage> messages, List<WhatsAppDeliveryStatus> statuses) {
        public Batch {
            messages = List.copyOf(messages);
            statuses = List.copyOf(statuses);
        }
    }

    public Batch parse(Map<String, Object> payload) {
        List<IncomingMessage> messages = new ArrayList<>();
        List<WhatsAppDeliveryStatus> statuses = new ArrayList<>();
        if (payload == null) return new Batch(messages, statuses);

        for (Map<?, ?> entry : maps(payload.get("entry"))) {
            for (Map<?, ?> change : maps(entry.get("changes"))) {
                Map<?, ?> value = mapValue(change.get("value"));
                if (value == null) continue;
                for (Map<?, ?> node : maps(value.get("messages"))) {
                    IncomingMessage message = parseMessage(node);
                    if (message != null) messages.add(message);
                }
                for (Map<?, ?> node : maps(value.get("statuses"))) {
                    WhatsAppDeliveryStatus status = parseStatus(node);
                    if (status != null) statuses.add(status);
                }
            }
        }
        return new Batch(messages, statuses);
    }

    private IncomingMessage parseMessage(Map<?, ?> message) {
        String from = normalizeWhatsAppNumber(stringValue(message.get("from")));
        String type = stringValue(message.get("type"));
        String messageId = stringValue(message.get("id"));

        if ("image".equals(type)) {
            Map<?, ?> imageData = mapValue(message.get("image"));
            String mediaId = imageData != null ? stringValue(imageData.get("id")) : null;
            return new IncomingMessage(messageId, from, MessageType.IMAGE, null, mediaId, null, null);
        }

        if ("text".equals(type)) {
            Map<?, ?> text = mapValue(message.get("text"));
            String body = text != null ? stringValue(text.get("body")) : null;
            return new IncomingMessage(messageId, from, MessageType.TEXT, body, null, null, null);
        }

        if ("location".equals(type)) {
            Map<?, ?> location = mapValue(message.get("location"));
            Double latitude = numberValue(location, "latitude");
            Double longitude = numberValue(location, "longitude");
            if (latitude == null || longitude == null) {
                return new IncomingMessage(messageId, from, MessageType.OTHER, null, null, null, null);
            }
            String mapsUrl = "https://maps.google.com/?q=" + latitude + "," + longitude;
            return new IncomingMessage(
                    messageId, from, MessageType.LOCATION, mapsUrl, null, latitude, longitude);
        }

        if ("button".equals(type)) {
            Map<?, ?> buttonData = mapValue(message.get("button"));
            String body = buttonData != null ? stringValue(buttonData.get("payload")) : null;
            if (body == null && buttonData != null) {
                body = stringValue(buttonData.get("text"));
            }
            if (body == null || body.isBlank()) return null;
            return new IncomingMessage(messageId, from, MessageType.INTERACTIVE, body, null, null, null);
        }

        if ("interactive".equals(type)) {
            String body = null;
            Map<?, ?> interactive = mapValue(message.get("interactive"));
            if (interactive != null) {
                if ("button_reply".equals(interactive.get("type"))) {
                    body = interactiveReplyId(interactive, "button_reply");
                } else if ("list_reply".equals(interactive.get("type"))) {
                    body = interactiveReplyId(interactive, "list_reply");
                }
            }
            if (body == null || body.isBlank()) return null;
            return new IncomingMessage(messageId, from, MessageType.INTERACTIVE, body, null, null, null);
        }

        return new IncomingMessage(messageId, from, MessageType.OTHER, null, null, null, null);
    }

    private WhatsAppDeliveryStatus parseStatus(Map<?, ?> node) {
        String messageId = stringValue(node.get("id"));
        String status = stringValue(node.get("status"));
        if (messageId == null || messageId.isBlank() || status == null || status.isBlank()) return null;

        List<Integer> errorCodes = new ArrayList<>();
        for (Map<?, ?> error : maps(node.get("errors"))) {
            if (error.get("code") instanceof Number code) errorCodes.add(code.intValue());
        }
        return new WhatsAppDeliveryStatus(messageId, status,
                normalizeWhatsAppNumber(stringValue(node.get("recipient_id"))),
                parseTimestamp(stringValue(node.get("timestamp"))), errorCodes);
    }

    private Instant parseTimestamp(String timestamp) {
        if (timestamp == null) return null;
        try {
            return Instant.ofEpochSecond(Long.parseLong(timestamp));
        } catch (NumberFormatException | DateTimeException exception) {
            return null;
        }
    }

    private String normalizeWhatsAppNumber(String phone) {
        return (phone != null && phone.startsWith("549")) ? "54" + phone.substring(3) : phone;
    }

    private Double numberValue(Map<?, ?> values, String key) {
        if (values == null || !(values.get(key) instanceof Number number)) {
            return null;
        }
        return number.doubleValue();
    }

    private String interactiveReplyId(Map<?, ?> interactive, String replyKey) {
        Object reply = interactive.get(replyKey);
        if (!(reply instanceof Map<?, ?> replyData)) {
            return null;
        }
        Object id = replyData.get("id");
        return id instanceof String value ? value : null;
    }

    private List<Map<?, ?>> maps(Object value) {
        if (!(value instanceof List<?> values)) return List.of();
        List<Map<?, ?>> result = new ArrayList<>();
        for (Object element : values) {
            if (element instanceof Map<?, ?> map) result.add(map);
        }
        return result;
    }

    private Map<?, ?> mapValue(Object value) {
        return value instanceof Map<?, ?> map ? map : null;
    }

    private String stringValue(Object value) {
        return value instanceof String string ? string : null;
    }
}
