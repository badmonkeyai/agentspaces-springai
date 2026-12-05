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

import ai.badmonkey.agentspaces.springai.support.TestPeer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The space session repository on two peers over TCP (srad/agentspaces-springai-agent.md SAA-M-02): one session
 * log, appended from both, stays one log in order; a replayed event is not appended twice; and of two appends that
 * expect the same version, one wins.
 */
class SpaceSessionRepositoryTcpTest {

    private static final String FOUNDING = "springai-sessions-v1";

    static TestPeer a;
    static TestPeer b;
    static SpaceSessionRepository onA;
    static SpaceSessionRepository onB;

    @BeforeAll
    static void start() throws Exception {
        int seed = TestPeer.freePort();
        a = TestPeer.start(FOUNDING, "test-fleet", seed, 0, "conversations");
        b = TestPeer.start(FOUNDING, "test-fleet", TestPeer.freePort(), seed, "conversations");
        onA = new SpaceSessionRepository(a.spaces.get("conversations"), Duration.ofHours(1), Duration.ofSeconds(30));
        onB = new SpaceSessionRepository(b.spaces.get("conversations"), Duration.ofHours(1), Duration.ofSeconds(30));
        Thread.sleep(1500); // membership settles
    }

    @AfterAll
    static void stop() {
        b.close();
        a.close();
    }

    private static SessionEvent user(String sessionId, String id, String text) {
        return SessionEvent.builder().id(id).sessionId(sessionId).message(new UserMessage(text)).build();
    }

    @Test
    @Timeout(120)
    void appendsFromBothPeersMakeOneLogInOrderAndAReplayIsNotAppendedTwice() throws Exception {
        String id = "s-" + UUID.randomUUID();
        onA.save(Session.builder().id(id).build());
        await(() -> onB.findById(id) != null, Duration.ofSeconds(15));

        SessionEvent first = user(id, "e-0", "hello");
        onA.appendEvent(first);
        await(() -> onB.findEvents(id, EventFilter.all()).size() == 1, Duration.ofSeconds(15));
        onB.appendEvent(first); // the replay of a retried append
        assertThat(onB.getEventVersion(id)).isEqualTo(1);

        List<CompletableFuture<Void>> writers = new ArrayList<>();
        for (SpaceSessionRepository repository : List.of(onA, onB)) {
            String peer = repository == onA ? "a" : "b";
            writers.add(CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 10; i++) {
                    repository.appendEvent(user(id, peer + "-" + i, peer + i));
                }
            }));
        }
        CompletableFuture.allOf(writers.toArray(CompletableFuture[]::new)).get();

        await(() -> onA.findEvents(id, EventFilter.all()).size() == 21
                && onB.findEvents(id, EventFilter.all()).size() == 21, Duration.ofSeconds(30));
        List<Long> seqs = onB.events(id).stream().map(e -> e.seq()).toList();
        assertThat(seqs).as("one log, no position taken twice").doesNotHaveDuplicates().hasSize(21);
        assertThat(onA.findEvents(id, EventFilter.all())).extracting(SessionEvent::getId)
                .isEqualTo(onB.findEvents(id, EventFilter.all()).stream().map(SessionEvent::getId).toList());
        assertThat(onA.getEventVersion(id)).isEqualTo(21);
    }

    @Test
    @Timeout(120)
    void ofTwoAppendsThatExpectTheSameVersionOneWins() throws Exception {
        String id = "s-" + UUID.randomUUID();
        onA.save(Session.builder().id(id).build());
        await(() -> onB.findById(id) != null, Duration.ofSeconds(15));

        CompletableFuture<Boolean> fromA = CompletableFuture.supplyAsync(() ->
                onA.appendEvents(id, List.of(user(id, "claim-a", "a")), 0));
        CompletableFuture<Boolean> fromB = CompletableFuture.supplyAsync(() ->
                onB.appendEvents(id, List.of(user(id, "claim-b", "b")), 0));

        assertThat(List.of(fromA.get(), fromB.get())).containsExactlyInAnyOrder(true, false);
        await(() -> onA.findEvents(id, EventFilter.all()).size() == 1, Duration.ofSeconds(15));
        assertThat(onB.getEventVersion(id)).isEqualTo(1);
    }

    private static void await(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(50);
        }
    }
}
