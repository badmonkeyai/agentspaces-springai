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

import ai.badmonkey.agentspaces.agent.TakeContext;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.advisor.SessionMemoryAdvisor;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Session memory for a fleet's {@code ChatClient}s (srad/agentspaces-springai-agent.md SAA-M-03, after
 * spring-ai-2.md §11.3): Spring AI's {@code SessionTurnAdvisor} and {@code SessionMemoryAdvisor}, each wrapped so a
 * request finds its session the fleet's way. A request that names a session ({@code MemoryAdvisor.CONVERSATION_ID},
 * which is the session advisors' key too) keeps it; otherwise the {@link ConversationIdResolver} chooses, by default the
 * take being worked; a request it cannot place passes through without memory, where Spring's advisors alone would
 * fail. A session created for a take is labelled with the agent ({@code agentName}) and the take's entry
 * ({@code agentspaces.take}), so {@code findByMetadata} finds it.
 *
 * <p>Tool calls and their results are stored with the turn, so a task resumed after a crash resumes inside its tool
 * loop instead of running the tools again.
 */
public final class FleetSessionAdvisors {

    /** Session metadata naming the take a session was created for. */
    public static final String TAKE_ATTRIBUTE = "agentspaces.take";

    private final List<Advisor> advisors;

    /**
     * Wraps Spring's session advisors.
     *
     * @param service  the session service
     * @param resolver chooses the session when a request names none
     * @param spring   adjusts Spring's builder: compaction, the memory window
     */
    public FleetSessionAdvisors(SessionService service, ConversationIdResolver resolver,
                                Consumer<SessionAdvisors.Builder> spring) {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(resolver, "resolver");
        SessionAdvisors.Builder builder = SessionAdvisors.builder(service);
        spring.accept(builder);
        this.advisors = builder.build().stream().<Advisor>map(a -> new Placed(a, resolver)).toList();
    }

    /** The two advisors, turn first, for {@code ChatClient.Builder.defaultAdvisors}. */
    public List<Advisor> advisors() {
        return advisors;
    }

    /** One of Spring's session advisors, given a session the fleet's way or skipped. */
    static final class Placed implements CallAdvisor, StreamAdvisor {

        private final Advisor delegate;
        private final ConversationIdResolver resolver;

        Placed(Advisor delegate, ConversationIdResolver resolver) {
            this.delegate = delegate;
            this.resolver = resolver;
        }

        @Override
        public String getName() {
            return "agentspaces." + delegate.getName();
        }

        @Override
        public int getOrder() {
            return delegate.getOrder();
        }

        @Override
        public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
            Optional<ChatClientRequest> placed = place(request);
            return placed.isPresent() ? ((CallAdvisor) delegate).adviseCall(placed.get(), chain)
                    : chain.nextCall(request);
        }

        @Override
        public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
            Optional<ChatClientRequest> placed = place(request);
            return placed.isPresent() ? ((StreamAdvisor) delegate).adviseStream(placed.get(), chain)
                    : chain.nextStream(request);
        }

        private Optional<ChatClientRequest> place(ChatClientRequest request) {
            if (request.context().get(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY) instanceof String id
                    && !id.isBlank()) {
                return Optional.of(request);
            }
            return resolver.resolve().map(id -> {
                ChatClientRequest.Builder builder = request.mutate()
                        .context(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, id);
                if (request.context().get(SessionMemoryAdvisor.SESSION_METADATA_CONTEXT_KEY) == null) {
                    TakeContext.current().ifPresent(take -> {
                        Map<String, Object> metadata = new LinkedHashMap<>();
                        metadata.put(SessionAttributes.AGENT_NAME, take.agent().encoded());
                        metadata.put(TAKE_ATTRIBUTE, take.entryId().value());
                        builder.context(SessionMemoryAdvisor.SESSION_METADATA_CONTEXT_KEY, metadata);
                    });
                }
                return builder.build();
            });
        }
    }
}
