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

import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.springai.model.wire.ConversationSnapshot;
import ai.badmonkey.agentspaces.springai.model.wire.SessionEventRecord;
import ai.badmonkey.agentspaces.springai.model.wire.SessionLock;
import ai.badmonkey.agentspaces.springai.model.wire.SessionRecord;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import static ai.badmonkey.agentspaces.api.space.Matchers.eq;

/**
 * Spring AI 2.1's {@link SessionRepository} over a space (srad/agentspaces-springai-agent.md SAA-M-02, after
 * spring-ai-2.md §11.3): a {@link SessionRecord} per session, a {@link SessionEventRecord} per event, and a
 * {@link SessionLock} that holds the log's head. Every change to a session takes its lock, writes, and writes the lock
 * back with the new head, so appends to one session are serialized across the fleet, and across runtimes, since
 * LangChain4j's store follows the same protocol. Within one JVM a striped lock also serializes them, so the
 * compare-and-swap of {@link #appendEvents} has exactly one winner here; across peers the lock is a take, with the
 * space's take semantics.
 *
 * <p>Entries are leased (SPEC P2): a session with an expiry keeps its entries until then plus a minute's grace; one
 * without keeps them for the repository's retention from each write. Creating a new session id is checked on this
 * peer: two peers that create the same new id at the same moment can both succeed.
 *
 * <p>Until 0.9.0, a session with no events is read once from F3's newest {@code ConversationSnapshot} of the same id,
 * and its messages are written as the session's first events (SAA-M-07), so a conversation that crosses the upgrade
 * keeps its history.
 */
public class SpaceSessionRepository implements SessionRepository {

    private static final int READ_LIMIT = 100_000;
    private static final Duration GRACE = Duration.ofMinutes(1);
    private static final Lease LOCK_LEASE = Lease.of(Duration.ofSeconds(30));
    private static final Lease RETIRE_LEASE = Lease.of(Duration.ofSeconds(30));

    private final Space space;
    private final Duration retention;
    private final Duration lockWait;
    private final ReentrantLock[] stripes = new ReentrantLock[64];
    private volatile boolean snapshotFallback = true;

    /**
     * Creates the repository.
     *
     * @param space     the space that holds the sessions
     * @param retention how long an entry of a session without an expiry lives from its write
     */
    public SpaceSessionRepository(Space space, Duration retention) {
        this(space, retention, Duration.ofSeconds(10));
    }

    /**
     * Creates the repository.
     *
     * @param space     the space that holds the sessions
     * @param retention how long an entry of a session without an expiry lives from its write
     * @param lockWait  how long a change waits for a session's lock held elsewhere
     */
    public SpaceSessionRepository(Space space, Duration retention, Duration lockWait) {
        this.space = Objects.requireNonNull(space, "space");
        this.retention = Objects.requireNonNull(retention, "retention");
        this.lockWait = Objects.requireNonNull(lockWait, "lockWait");
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new ReentrantLock();
        }
    }

    /**
     * Turns the F3 snapshot fallback on or off (on by default in 0.8.0; removed in 0.9.0).
     *
     * @param on read a session with no events from its newest {@code ConversationSnapshot}
     * @return this repository
     */
    public SpaceSessionRepository snapshotFallback(boolean on) {
        this.snapshotFallback = on;
        return this;
    }

    // ---------------------------------------------------------------- sessions

    @Override
    public Session save(Session session) {
        Objects.requireNonNull(session, "session");
        return local(session.id(), () -> {
            Optional<SessionRecord> existing = record(session.id());
            if (existing.isEmpty()) {
                create(SessionRecords.toRecord(session));
                return session;
            }
            return changed(session.id(), head -> {
                SessionRecord updated = new SessionRecord(session.id(), existing.get().createdAt(),
                        session.expiresAt(), SessionRecords.toRecord(session).metadata());
                replaceRecord(updated);
                return new Change<>(head, SessionRecords.fromRecord(updated));
            });
        });
    }

    @Override
    public boolean saveIfAbsent(Session session) {
        Objects.requireNonNull(session, "session");
        return local(session.id(), () -> {
            if (record(session.id()).isPresent()) {
                return false;
            }
            create(SessionRecords.toRecord(session));
            return true;
        });
    }

    @Override
    public Session findById(String sessionId) {
        requireId(sessionId);
        return record(sessionId).map(SessionRecords::fromRecord).orElse(null);
    }

    @Override
    public List<Session> findByMetadata(String name, String value) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be null or empty");
        }
        Objects.requireNonNull(value, "value");
        return space.readAll(Template.of(SessionRecord.class), READ_LIMIT).stream()
                .filter(r -> r.metadata().containsKey(name))
                .map(SessionRecords::fromRecord)
                .filter(s -> value.equals(String.valueOf(s.metadata().get(name))))
                .sorted(Comparator.comparing(Session::createdAt).thenComparing(Session::id))
                .toList();
    }

    @Override
    public void delete(String sessionId) {
        requireId(sessionId);
        local(sessionId, () -> {
            if (record(sessionId).isEmpty()) {
                return null;
            }
            TakenEntry<SessionLock> lock = takeLock(sessionId);
            retire(Template.of(SessionEventRecord.class).where("sessionId", eq(sessionId)));
            retire(recordTemplate(sessionId));
            space.complete(lock);
            return null;
        });
    }

    @Override
    public int deleteExpiredSessions(Instant before) {
        Objects.requireNonNull(before, "before");
        int deleted = 0;
        for (SessionRecord record : space.readAll(Template.of(SessionRecord.class), READ_LIMIT)) {
            if (record.expiresAt() != null && record.expiresAt().isBefore(before)) {
                delete(record.sessionId());
                deleted++;
            }
        }
        return deleted;
    }

    // ---------------------------------------------------------------- events

    @Override
    public void appendEvent(SessionEvent event) {
        Objects.requireNonNull(event, "event");
        String sessionId = event.getSessionId();
        SessionRecord session = existing(sessionId);
        local(sessionId, () -> changed(sessionId, head -> {
            if (has(sessionId, event.getId())) {
                return new Change<>(head, null); // idempotent replay: already committed
            }
            long seq = head.seq() + 1;
            long version = head.version() + 1;
            space.write(SessionRecords.toRecord(event, seq, version), lease(session));
            return new Change<>(new SessionLock(sessionId, seq, version), null);
        }));
    }

    @Override
    public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
        requireId(sessionId);
        if (events == null || events.isEmpty()) {
            throw new IllegalArgumentException("events must not be empty");
        }
        SessionRecord session = existing(sessionId);
        return local(sessionId, () -> changed(sessionId, head -> {
            if (head.version() != expectedVersion) {
                return new Change<>(head, false);
            }
            Set<String> ids = new HashSet<>();
            for (SessionEvent event : events) {
                if (!sessionId.equals(event.getSessionId())) {
                    throw new IllegalArgumentException("Event '" + event.getId() + "' belongs to session '"
                            + event.getSessionId() + "'");
                }
                if (!ids.add(event.getId()) || has(sessionId, event.getId())) {
                    throw new IllegalArgumentException("Event id '" + event.getId()
                            + "' is already in the log of session " + sessionId);
                }
            }
            long seq = head.seq();
            long version = head.version() + 1;
            Lease lease = lease(session);
            for (SessionEvent event : events) {
                space.write(SessionRecords.toRecord(event, ++seq, version), lease);
            }
            return new Change<>(new SessionLock(sessionId, seq, version), true);
        }));
    }

    @Override
    public long getEventVersion(String sessionId) {
        requireId(sessionId);
        Optional<SessionLock> head = space.read(lockTemplate(sessionId));
        if (head.isPresent()) {
            return head.get().version();
        }
        // the lock is held by a writer right now, or the session is gone: the events say how far the log got
        return events(sessionId).stream().mapToLong(SessionEventRecord::version).max().orElse(0L);
    }

    @Override
    public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
        requireId(sessionId);
        Objects.requireNonNull(filter, "filter");
        List<SessionEvent> events = events(sessionId).stream().map(SessionRecords::fromRecord).toList();
        if (events.isEmpty() && snapshotFallback) {
            events = fromSnapshot(sessionId);
        }
        return filter.apply(events);
    }

    /** Session metadata on events rewritten from an F3 snapshot. */
    public static final String MIGRATED_FROM = "agentspaces.migratedFrom";

    @SuppressWarnings("deprecation")
    private List<SessionEvent> fromSnapshot(String sessionId) {
        Optional<ConversationSnapshot> snapshot = space.readAll(Template.of(ConversationSnapshot.class)
                .where("conversationId", eq(sessionId)), READ_LIMIT).stream()
                .max(Comparator.comparingLong(ConversationSnapshot::version));
        if (snapshot.isEmpty() || snapshot.get().messages().isEmpty()) {
            return List.of();
        }
        List<SessionEvent> migrated = new ArrayList<>();
        Instant now = Instant.now();
        int i = 0;
        for (org.springframework.ai.chat.messages.Message message
                : ai.badmonkey.agentspaces.springai.model.WireMapping.fromWire(snapshot.get().messages())) {
            migrated.add(SessionEvent.builder().id("snapshot-" + snapshot.get().version() + "-" + i++)
                    .sessionId(sessionId).timestamp(now).message(message)
                    .metadata(MIGRATED_FROM, "ConversationSnapshot").build());
        }
        if (record(sessionId).isEmpty()) {
            return migrated; // nothing to append to yet; the session's first append writes its own events
        }
        appendEvents(sessionId, migrated, 0); // false when another writer got there first: read what it wrote
        retire(Template.of(ConversationSnapshot.class).where("conversationId", eq(sessionId)));
        return events(sessionId).stream().map(SessionRecords::fromRecord).toList();
    }

    // ---------------------------------------------------------------- internals

    /** A change's new head and its result. */
    private record Change<R>(SessionLock head, R result) {
    }

    /** The session's events in log order. */
    List<SessionEventRecord> events(String sessionId) {
        List<SessionEventRecord> events = new ArrayList<>(space.readAll(
                Template.of(SessionEventRecord.class).where("sessionId", eq(sessionId)), READ_LIMIT));
        events.sort(Comparator.comparingLong(SessionEventRecord::seq));
        return events;
    }

    private Optional<SessionRecord> record(String sessionId) {
        return space.readAll(recordTemplate(sessionId), READ_LIMIT).stream()
                .min(Comparator.comparing(SessionRecord::createdAt));
    }

    private SessionRecord existing(String sessionId) {
        requireId(sessionId);
        return record(sessionId).orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
    }

    private boolean has(String sessionId, String eventId) {
        return space.read(Template.of(SessionEventRecord.class).where("sessionId", eq(sessionId))
                .where("eventId", eq(eventId))).isPresent();
    }

    private void create(SessionRecord record) {
        Lease lease = lease(record);
        space.write(record, lease);
        space.write(new SessionLock(record.sessionId(), 0, 0), lease);
    }

    private void replaceRecord(SessionRecord updated) {
        Lease lease = lease(updated);
        Optional<TakenEntry<SessionRecord>> old = space.take(recordTemplate(updated.sessionId()), RETIRE_LEASE,
                Duration.ZERO);
        if (old.isPresent()) {
            space.complete(old.get(), updated, lease);
        } else {
            space.write(updated, lease);
        }
    }

    /** Takes the session's lock, runs the change, and writes the lock back with the change's head. */
    private <R> R changed(String sessionId, Function<SessionLock, Change<R>> change) {
        TakenEntry<SessionLock> lock = takeLock(sessionId);
        SessionLock head = lock.entry();
        try {
            Change<R> done = change.apply(head);
            head = done.head();
            return done.result();
        } finally {
            space.complete(lock, head, record(sessionId).map(this::lease).orElse(Lease.of(retention)));
        }
    }

    private TakenEntry<SessionLock> takeLock(String sessionId) {
        return space.take(lockTemplate(sessionId), LOCK_LEASE, lockWait).orElseThrow(() ->
                new IllegalStateException("session " + sessionId + " is busy: its lock was not free within "
                        + lockWait));
    }

    private void retire(Template<?> template) {
        while (true) {
            Optional<? extends TakenEntry<?>> taken = space.take(template, RETIRE_LEASE, Duration.ZERO);
            if (taken.isEmpty()) {
                return;
            }
            space.complete(taken.get());
        }
    }

    private Lease lease(SessionRecord record) {
        if (record.expiresAt() == null) {
            return Lease.of(retention);
        }
        Duration left = Duration.between(Instant.now(), record.expiresAt());
        return Lease.of((left.isNegative() ? Duration.ZERO : left).plus(GRACE));
    }

    private <R> R local(String sessionId, java.util.function.Supplier<R> body) {
        ReentrantLock stripe = stripes[Math.floorMod(sessionId.hashCode(), stripes.length)];
        stripe.lock();
        try {
            return body.get();
        } finally {
            stripe.unlock();
        }
    }

    private static Template<SessionRecord> recordTemplate(String sessionId) {
        return Template.of(SessionRecord.class).where("sessionId", eq(sessionId));
    }

    private static Template<SessionLock> lockTemplate(String sessionId) {
        return Template.of(SessionLock.class).where("sessionId", eq(sessionId));
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be null or empty");
        }
    }
}
