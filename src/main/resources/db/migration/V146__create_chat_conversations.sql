CREATE TABLE chat_conversations (
    id BIGSERIAL PRIMARY KEY,
    phone_number VARCHAR(30) NOT NULL UNIQUE,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    last_message_at TIMESTAMP,
    last_message_id BIGINT REFERENCES chat_messages(id),
    unread_count INTEGER NOT NULL DEFAULT 0 CHECK (unread_count >= 0),
    last_read_message_id BIGINT REFERENCES chat_messages(id),
    resolved_at TIMESTAMP,
    resolved_by VARCHAR(255),
    created_at TIMESTAMP NOT NULL DEFAULT LOCALTIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT LOCALTIMESTAMP
);

CREATE INDEX idx_chat_messages_latest ON chat_messages (phone_number, timestamp DESC, id DESC);

-- Misma hora local que ChatMessage. El historial sin sesión se archiva sin atribuirlo a un operador.
WITH latest AS (
    SELECT DISTINCT ON (phone_number) phone_number, id, timestamp
    FROM chat_messages ORDER BY phone_number, timestamp DESC, id DESC
), migration AS (
    SELECT CURRENT_TIMESTAMP AT TIME ZONE 'America/Argentina/Cordoba' AS at_local
)
INSERT INTO chat_conversations (phone_number, status, last_message_at, last_message_id,
                                last_read_message_id, resolved_at, created_at, updated_at)
SELECT COALESCE(s.phone_number, m.phone_number),
       CASE WHEN s.id IS NULL THEN 'RESOLVED' ELSE 'OPEN' END,
       COALESCE(m.timestamp, s.last_interaction), m.id, m.id,
       CASE WHEN s.id IS NULL THEN at_local END, at_local, at_local
FROM conversation_sessions s FULL JOIN latest m USING (phone_number)
CROSS JOIN migration;

CREATE INDEX idx_chat_conversations_status_activity
    ON chat_conversations (status, last_message_at DESC NULLS LAST, id DESC);
CREATE INDEX idx_chat_conversations_activity
    ON chat_conversations (last_message_at DESC NULLS LAST, id DESC);
