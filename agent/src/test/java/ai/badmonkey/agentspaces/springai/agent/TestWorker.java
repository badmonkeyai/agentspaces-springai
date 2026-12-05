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
package ai.badmonkey.agentspaces.springai.agent;

import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * A fleet worker for tests: takes inputs of one type from a space and answers them, the way a served agent
 * (copying the reply tag) or a plain {@code @SpaceTake} worker (copying nothing) does. A crashing worker takes one
 * input under a short lease and never completes it.
 */
final class TestWorker<I> implements AutoCloseable {

    private final Thread thread;
    private volatile boolean running = true;
    final AtomicInteger handled = new AtomicInteger();

    private TestWorker(String name, Space space, Template<I> template, Function<I, Object> answer, boolean copyTags,
                       Duration takeLease, boolean crash) {
        thread = Thread.ofVirtual().name(name).start(() -> {
            while (running) {
                Optional<TakenEntry<I>> taken = space.take(template, Lease.of(takeLease), Duration.ofMillis(100));
                if (taken.isEmpty()) {
                    continue;
                }
                if (crash) {
                    handled.incrementAndGet();
                    return; // holds the take until its lease lapses, as a crashed process would
                }
                Object result = answer.apply(taken.get().entry());
                String reply = taken.get().tags().get(FleetAgent.REPLY_TAG);
                if (copyTags && reply != null) {
                    space.write(result, Lease.of(Duration.ofMinutes(1)), Map.of(FleetAgent.REPLY_TAG, reply));
                } else {
                    space.write(result, Lease.of(Duration.ofMinutes(1)));
                }
                space.complete(taken.get());
                handled.incrementAndGet();
            }
        });
    }

    /** A served-agent worker: copies the reply tag onto its result. */
    static <I> TestWorker<I> served(Space space, Class<I> in, Function<I, Object> answer) {
        return new TestWorker<>("served", space, Template.of(in), answer, true, Duration.ofMinutes(1), false);
    }

    /** A served function addressed by tag (an {@code embabel-action}): claims only entries tagged for it. */
    static <I> TestWorker<I> addressed(Space space, Class<I> in, String address, Function<I, Object> answer) {
        return new TestWorker<>("addressed", space, Template.of(in).whereTag("aspace.action", Matchers.eq(address)),
                answer, true, Duration.ofMinutes(1), false);
    }

    /** A plain worker that copies no tags, matched by shared record fields. */
    static <I> TestWorker<I> plain(Space space, Class<I> in, Function<I, Object> answer) {
        return new TestWorker<>("plain", space, Template.of(in), answer, false, Duration.ofMinutes(1), false);
    }

    /** A worker that takes one input under a short lease and dies holding it. */
    static <I> TestWorker<I> crashing(Space space, Class<I> in, Duration takeLease) {
        return new TestWorker<>("crashing", space, Template.of(in), x -> null, false, takeLease, true);
    }

    @Override
    public void close() throws InterruptedException {
        running = false;
        thread.join(Duration.ofSeconds(5));
    }
}
