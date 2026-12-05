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
package ai.badmonkey.agentspaces.springai.autoconfigure;

import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.springai.memory.ConversationIdResolver;
import ai.badmonkey.agentspaces.springai.memory.FleetSessionAdvisors;
import ai.badmonkey.agentspaces.springai.memory.SpaceSessionRepository;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientBuilderCustomizer;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.time.Duration;

/**
 * F3 after 0.8.0: session memory in a replicated space (srad/agentspaces-springai-agent.md SAA-M-03, after
 * spring-ai-2.md §11.3), on with {@code agentspaces.springai.memory.enabled=true}. A {@link SpaceSessionRepository}
 * unless the application has its own {@link SessionRepository}; a {@link SessionService} over it unless the
 * application has one; and {@link FleetSessionAdvisors} on every auto-configured {@code ChatClient}. This
 * configuration runs before Spring AI's {@code SessionServiceAutoConfiguration}, so the session service follows
 * {@code agentspaces.springai.memory.ttl} and Spring's own service backs off.
 */
@AutoConfiguration(after = AgentSpacesSpringAiAutoConfiguration.class,
        beforeName = {"org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration",
                "org.springframework.ai.model.chat.memory.autoconfigure.ChatMemoryAutoConfiguration"})
@ConditionalOnClass({ChatClient.class, SessionService.class})
@ConditionalOnBean(FleetContext.class)
@ConditionalOnProperty(prefix = "agentspaces.springai.memory", name = "enabled", havingValue = "true")
public class FleetMemoryAutoConfiguration {

    /** F3's snapshot lease, kept as the default time to live. */
    static final Duration DEFAULT_TTL = Duration.ofHours(24);

    /**
     * Sessions in the configured space.
     *
     * @param fleet       the fleet context
     * @param properties  the properties
     * @param environment the environment, for {@code spring.ai.session.time-to-live}
     * @return the repository
     */
    @Bean
    @ConditionalOnMissingBean(SessionRepository.class)
    public SpaceSessionRepository spaceSessionRepository(FleetContext fleet, AgentSpacesSpringAiProperties properties,
                                                         Environment environment) {
        AgentSpacesSpringAiProperties.Memory memory = properties.memory();
        return new SpaceSessionRepository(fleet.requiredSpace(memory.space(), "agentspaces.springai.memory.space"),
                ttl(memory, environment)).snapshotFallback(memory.snapshotFallback());
    }

    /**
     * The session service.
     *
     * @param repository  the repository
     * @param properties  the properties
     * @param environment the environment, for {@code spring.ai.session.*}
     * @return the service
     */
    @Bean
    @ConditionalOnMissingBean
    public SessionService sessionService(SessionRepository repository, AgentSpacesSpringAiProperties properties,
                                         Environment environment) {
        return DefaultSessionService.builder().sessionRepository(repository)
                .defaultTimeToLive(ttl(properties.memory(), environment))
                .allowSystemMessages(Binder.get(environment).bind("spring.ai.session.allow-system-messages",
                        Boolean.class).orElse(false))
                .build();
    }

    /**
     * The default conversation key, from {@code memory.conversation-id}.
     *
     * @param properties the properties
     * @return the resolver
     */
    @Bean
    @ConditionalOnMissingBean
    public ConversationIdResolver conversationIdResolver(AgentSpacesSpringAiProperties properties) {
        return ConversationIdResolver.of(properties.memory().conversationId());
    }

    /**
     * Spring's session advisors, placed the fleet's way: the window and compaction from the properties.
     *
     * @param service    the session service
     * @param resolver   the conversation resolver
     * @param properties the properties
     * @param chatModel  the application's chat model, for {@code compaction.summarize}
     * @return the advisors
     */
    @Bean
    @ConditionalOnMissingBean
    public FleetSessionAdvisors fleetSessionAdvisors(SessionService service, ConversationIdResolver resolver,
                                                     AgentSpacesSpringAiProperties properties,
                                                     ObjectProvider<ChatModel> chatModel) {
        AgentSpacesSpringAiProperties.Memory memory = properties.memory();
        AgentSpacesSpringAiProperties.Compaction compaction = memory.compaction();
        return new FleetSessionAdvisors(service, resolver, builder -> {
            if (memory.window() > 0) {
                builder.memory(m -> m.eventFilter(EventFilter.lastN(memory.window())));
            }
            if (compaction.turns() != null) {
                WindowCompactionStrategy.Builder strategy = WindowCompactionStrategy.builder()
                        .lastTurns(compaction.keepTurns() != null ? compaction.keepTurns()
                                : Math.max(1, compaction.turns() / 2));
                if (compaction.summarize()) {
                    strategy.summarizer(ChatModelSummarizer.builder(chatModel.getObject()).build());
                }
                builder.compaction(new TurnCountTrigger(compaction.turns()), strategy.build())
                        .asyncCompaction(compaction.async());
            }
        });
    }

    /**
     * Adds the session advisors to every auto-configured ChatClient.
     *
     * @param advisors the advisors
     * @return the customizer
     */
    @Bean
    public ChatClientBuilderCustomizer fleetSessionChatClientCustomizer(FleetSessionAdvisors advisors) {
        return builder -> builder.defaultAdvisors(advisors.advisors());
    }

    static Duration ttl(AgentSpacesSpringAiProperties.Memory memory, Environment environment) {
        if (memory.ttl() != null) {
            return memory.ttl();
        }
        return Binder.get(environment).bind("spring.ai.session.time-to-live", Duration.class).orElse(DEFAULT_TTL);
    }
}
