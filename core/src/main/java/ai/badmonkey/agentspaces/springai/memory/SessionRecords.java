/*
 * Copyright 2026 Bad Monkey, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.badmonkey.agentspaces.springai.memory;

import ai.badmonkey.agentspaces.springai.model.WireMapping;
import ai.badmonkey.agentspaces.springai.model.wire.SessionEventRecord;
import ai.badmonkey.agentspaces.springai.model.wire.SessionRecord;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Converts Spring AI's sessions and session events to the shared records of {@code agentspaces-model-wire} and back
 * (srad/agentspaces-springai-agent.md SAA-M-01). A message goes through {@link WireMapping}, so its parts (reasoning,
 * provider payloads) land in {@code WireMessage}; metadata and payload values are JSON-encoded one by one, so numbers,
 * booleans and maps come back as the types the JSON reader gives (a small integer as {@code Integer}).
 */
public final class SessionRecords {

    private static final JsonMapper JSON = JsonMapper.shared();

    private SessionRecords() {
    }

    /** A session as its record. */
    public static SessionRecord toRecord(Session session) {
        return new SessionRecord(session.id(), session.createdAt(), session.expiresAt(), encode(session.metadata()));
    }

    /** A record as its session. */
    public static Session fromRecord(SessionRecord record) {
        return Session.builder().id(record.sessionId()).createdAt(record.createdAt()).expiresAt(record.expiresAt())
                .metadata(decode(record.metadata())).build();
    }

    /**
     * An event as its record.
     *
     * @param event   the event
     * @param seq     its position in the log
     * @param version the log's version after the append that writes it
     * @return the record
     */
    public static SessionEventRecord toRecord(SessionEvent event, long seq, long version) {
        boolean message = event.hasMessage();
        return new SessionEventRecord(event.getId(), event.getSessionId(), seq, version, event.getTimestamp(),
                event.getType().name(), message ? event.getMessageType().name() : "",
                message ? event.getMessage().getText() : "", message ? WireMapping.toWire(event.getMessage()) : null,
                encode(event.getPayload()), encode(event.getMetadata()), event.isSynthetic());
    }

    /** A record as its event. */
    public static SessionEvent fromRecord(SessionEventRecord record) {
        SessionEvent.Builder builder = SessionEvent.builder().id(record.eventId()).sessionId(record.sessionId())
                .timestamp(record.timestamp()).type(EventType.of(record.type()))
                .payload(decode(record.payload())).metadata(decode(record.metadata()));
        if (record.message() != null) {
            builder.message(WireMapping.fromWire(record.message()));
        }
        return builder.build();
    }

    /** JSON-encodes every value. */
    public static Map<String, String> encode(Map<String, ?> values) {
        Map<String, String> out = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (value != null) {
                out.put(key, JSON.writeValueAsString(value));
            }
        });
        return out;
    }

    /** Decodes JSON-encoded values; a value that is not JSON is kept as its text. */
    public static Map<String, Object> decode(Map<String, String> values) {
        Map<String, Object> out = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            Object decoded;
            try {
                decoded = JSON.readValue(value, Object.class);
            } catch (JacksonException e) {
                decoded = value;
            }
            if (decoded != null) {
                out.put(key, decoded);
            }
        });
        return out;
    }
}
