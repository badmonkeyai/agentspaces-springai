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
package ai.badmonkey.agentspaces.springai.usage;

import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.springai.model.wire.ModelUsage;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.observation.ChatModelObservationContext;

import java.util.Objects;

/**
 * Turns Spring AI's {@code gen_ai.client.operation} observations into fleet
 * usage. Spring Boot registers every {@code ObservationHandler} bean with the
 * {@code ObservationRegistry}, so this sees every provider model call in the
 * process, including calls that bypass {@code ChatClient}, and attributes each
 * to the agent whose take is in flight. Calls made through {@code FleetChatModel}
 * are counted where their provider runs, on the model server, so fleet totals
 * never count a call twice.
 */
public class FleetUsageObservationHandler implements ObservationHandler<ChatModelObservationContext> {

    private final java.util.function.Supplier<UsageSink> sink;
    private final java.util.function.Supplier<String> peer;

    /**
     * Creates the handler.
     *
     * @param sink where usage goes
     * @param peer this peer, for attribution
     */
    public FleetUsageObservationHandler(UsageSink sink, String peer) {
        Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(peer, "peer");
        this.sink = () -> sink;
        this.peer = () -> peer;
    }

    /**
     * Creates the handler over a sink and a peer resolved at the first model call, not at construction. The
     * observation registry builds its handlers before the fleet exists, and the fleet's own instrumentation needs the
     * registry: resolving them eagerly is a cycle when {@code agentspaces-observability} is on the classpath (found by
     * the model desk, srad/springai-callback-updates.md §10.14).
     *
     * @param sink where usage goes, resolved once
     * @param peer this peer, resolved once
     */
    public FleetUsageObservationHandler(java.util.function.Supplier<UsageSink> sink,
                                        java.util.function.Supplier<String> peer) {
        Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(peer, "peer");
        this.sink = memo(sink);
        this.peer = memo(peer);
    }

    private static <T> java.util.function.Supplier<T> memo(java.util.function.Supplier<T> supplier) {
        java.util.concurrent.atomic.AtomicReference<T> held = new java.util.concurrent.atomic.AtomicReference<>();
        return () -> {
            T value = held.get();
            if (value == null) {
                value = Objects.requireNonNull(supplier.get());
                held.compareAndSet(null, value);
            }
            return held.get();
        };
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatModelObservationContext;
    }

    private static final String STARTED = FleetUsageObservationHandler.class.getName() + ".started";

    @Override
    public void onStart(ChatModelObservationContext context) {
        context.put(STARTED, System.nanoTime());
    }

    @Override
    public void onStop(ChatModelObservationContext context) {
        ChatResponse response = context.getResponse();
        if (response == null || response.getMetadata() == null || response.getMetadata().getUsage() == null) {
            return;
        }
        Usage usage = response.getMetadata().getUsage();
        String requested = context.getRequest() != null && context.getRequest().getOptions() != null
                ? context.getRequest().getOptions().getModel() : null;
        String model = response.getMetadata().getModel();
        if (model == null || model.isBlank()) {
            model = requested != null ? requested : "unknown";
        }
        String provider = context.getOperationMetadata() == null ? "" : context.getOperationMetadata().provider();
        java.util.Optional<TakeContext> take = TakeContext.current();
        String agent = take.map(t -> t.agent().encoded()).orElse("");
        // srad/agentspaces-springai-agent.md §10.5: the model asked for (a gateway may answer with another), the
        // prompt-cache share of the input, the requester a fleet model call was served for, the take the call ran
        // under (<agent>:<entry id>, a served Spring AI Agent's run id, or the caller's run for a served fleet call), the call's duration, the provider's id.
        // A served fleet model call counts under the caller's run (ModelRequest.run), not the server's own take.
        String run = UsageAttribution.run().orElseGet(() -> take.map(t -> t.agent().localName() + ":" + t.entryId())
                .orElse(""));
        Long started = context.get(STARTED);
        long millis = started == null ? 0 : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        sink.get().record(new ModelUsage(model, provider == null ? "" : provider, value(usage.getPromptTokens()),
                value(usage.getCompletionTokens()), value(usage.getTotalTokens()), agent, peer.get(),
                requested == null ? "" : requested, longValue(usage.getCacheReadInputTokens()),
                longValue(usage.getCacheWriteInputTokens()), UsageAttribution.requester().orElse(""), run, millis,
                response.getMetadata().getId()));
    }

    private static long longValue(Long tokens) {
        return tokens == null ? 0 : tokens;
    }

    private static long value(Integer tokens) {
        return tokens == null ? 0 : tokens;
    }
}
