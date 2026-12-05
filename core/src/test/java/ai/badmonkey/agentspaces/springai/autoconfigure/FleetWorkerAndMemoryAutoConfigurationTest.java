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

import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.springai.memory.ConversationIdResolver;
import ai.badmonkey.agentspaces.springai.memory.FleetSessionAdvisors;
import ai.badmonkey.agentspaces.springai.memory.SpaceSessionRepository;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import java.time.Duration;
import ai.badmonkey.agentspaces.springai.support.FakeTake;
import ai.badmonkey.agentspaces.springai.support.FleetApps;
import ai.badmonkey.agentspaces.springai.support.ScriptedChatModel;
import ai.badmonkey.agentspaces.springai.worker.TakeContextAccessor;
import ai.badmonkey.agentspaces.springai.worker.TakeLeaseAdvisor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.chat.memory.autoconfigure.ChatMemoryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class FleetWorkerAndMemoryAutoConfigurationTest {

    private static ApplicationContextRunner runner(String... spaces) {
        return FleetApps.runner(spaces)
                .withConfiguration(AutoConfigurations.of(ChatClientAutoConfiguration.class,
                        ChatMemoryAutoConfiguration.class, SessionServiceAutoConfiguration.class))
                .withUserConfiguration(ModelConfig.class);
    }

    @Test
    void everyAutoConfiguredChatClientRenewsTheWorkersTake() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(TakeLeaseAdvisor.class);
            assertThat(context).hasSingleBean(TakeContextAccessor.class);
            ChatClient chat = context.getBean(ChatClient.Builder.class).build();
            FakeTake take = new FakeTake();
            TakeContext.bind(take.context("worker"));
            try {
                chat.prompt().user("hello").call().content();
            } finally {
                TakeContext.unbind();
            }
            assertThat(take.renewals).as("the customizer added the advisor").hasValue(1);
        });
    }

    @Test
    void theTakeLeaseAdvisorCanBeSwitchedOff() {
        runner().withPropertyValues("agentspaces.springai.take-lease.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(TakeLeaseAdvisor.class);
        });
    }

    @Test
    void memoryIsOffByDefaultAndSpringAisInMemoryDefaultApplies() {
        runner().run(context -> {
            assertThat(context).doesNotHaveBean(FleetSessionAdvisors.class);
            assertThat(context).doesNotHaveBean(SessionRepository.class);
            assertThat(context.getBean(ChatMemoryRepository.class)).isInstanceOf(InMemoryChatMemoryRepository.class);
        });
    }

    @Test
    void enabledMemoryIsASessionLogInTheSpaceAndSpringsSessionServiceBacksOff() {
        runner("work", "conversations").withPropertyValues("agentspaces.springai.memory.enabled=true",
                        "agentspaces.springai.memory.conversation-id=agent")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionRepository.class)).isInstanceOf(SpaceSessionRepository.class);
                    assertThat(context).hasSingleBean(SessionService.class);
                    assertThat(context).hasSingleBean(FleetSessionAdvisors.class);
                    FakeTake take = new FakeTake();
                    TakeContext worker = take.context("researcher");
                    TakeContext.bind(worker);
                    try {
                        assertThat(context.getBean(ConversationIdResolver.class).resolve())
                                .contains(worker.agent().encoded());
                        context.getBean(ChatClient.Builder.class).build().prompt().user("remember").call().content();
                    } finally {
                        TakeContext.unbind();
                    }
                    SessionRepository sessions = context.getBean(SessionRepository.class);
                    String id = worker.agent().encoded();
                    assertThat(sessions.findEvents(id, EventFilter.all())).extracting(e -> e.getMessage().getText())
                            .containsExactly("remember", "ok");
                    assertThat(sessions.findById(id).metadata())
                            .containsEntry(SessionAttributes.AGENT_NAME, id)
                            .containsEntry(FleetSessionAdvisors.TAKE_ATTRIBUTE, worker.entryId().value());
                    assertThat(sessions.findById(id).expiresAt()).as("24 h by default")
                            .isBetween(java.time.Instant.now().plus(Duration.ofHours(23)),
                                    java.time.Instant.now().plus(Duration.ofHours(25)));
                });
    }

    @Test
    void theWindowCompactionAndTimeToLiveBind() {
        runner("work", "conversations").withPropertyValues("agentspaces.springai.memory.enabled=true",
                        "agentspaces.springai.memory.max-messages=8",
                        "agentspaces.springai.memory.compaction.turns=10",
                        "spring.ai.session.time-to-live=2h")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentSpacesSpringAiProperties.Memory memory =
                            context.getBean(AgentSpacesSpringAiProperties.class).memory();
                    assertThat(memory.window()).as("max-messages is an alias of window").isEqualTo(8);
                    assertThat(memory.compaction().turns()).isEqualTo(10);
                    SessionService service = context.getBean(SessionService.class);
                    assertThat(service.create(CreateSessionRequest.builder().id("s-ttl").build()).expiresAt())
                            .as("spring.ai.session.time-to-live applies when memory.ttl is unset")
                            .isBefore(java.time.Instant.now().plus(Duration.ofHours(3)));
                });
    }

    /**
     * A message larger than the 64 KiB inline limit: the space refuses such an
     * entry unless it travels content-addressed over the group's block exchange,
     * so appending and reading it back proves the CID path.
     */
    @Test
    void aMessageLargerThanTheInlineLimitTravelsContentAddressed() {
        runner("work", "conversations").withPropertyValues("agentspaces.springai.memory.enabled=true")
                .run(context -> {
                    SessionRepository repository = context.getBean(SessionRepository.class);
                    String long_ = "x".repeat(100 * 1024);
                    repository.save(Session.builder().id("big").build());
                    repository.appendEvent(SessionEvent.builder().sessionId("big")
                            .message(new org.springframework.ai.chat.messages.UserMessage(long_)).build());
                    assertThat(repository.findEvents("big", EventFilter.all())).singleElement()
                            .satisfies(e -> assertThat(e.getMessage().getText()).hasSize(100 * 1024));
                });
    }

    @Test
    void enabledMemoryWithoutItsSpaceFailsWithTheYamlThatAddsIt() {
        runner().withPropertyValues("agentspaces.springai.memory.enabled=true").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("agentspaces.springai.memory.space")
                        .hasMessageContaining("- name: conversations"));
    }

    @Test
    void anApplicationRepositoryOrResolverReplacesTheDefault() {
        runner("work", "conversations").withPropertyValues("agentspaces.springai.memory.enabled=true")
                .withUserConfiguration(Overrides.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionRepository.class)).isSameAs(Overrides.REPOSITORY);
                    assertThat(context).doesNotHaveBean(SpaceSessionRepository.class);
                    assertThat(context.getBean(ConversationIdResolver.class)).isSameAs(Overrides.RESOLVER);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class ModelConfig {
        @Bean
        ChatModel chatModel() {
            return ScriptedChatModel.answering("ok");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Overrides {
        static final SessionRepository REPOSITORY = InMemorySessionRepository.builder().build();
        static final ConversationIdResolver RESOLVER = () -> Optional.of("tenant-1");

        @Bean
        SessionRepository repository() {
            return REPOSITORY;
        }

        @Bean
        ConversationIdResolver resolver() {
            return RESOLVER;
        }
    }
}
