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
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import ai.badmonkey.agentspaces.springai.model.WireMapping;
import ai.badmonkey.agentspaces.springai.model.wire.ConversationSnapshot;
import ai.badmonkey.agentspaces.springai.support.FakeTake;
import ai.badmonkey.agentspaces.springai.support.ScriptedChatModel;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Template;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.MemoryAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session memory the fleet's way (srad/agentspaces-springai-agent.md SAA-M-03, M-07): Spring's session advisors
 * placed by the resolver, over the space repository, and F3 conversations read once from their snapshot.
 */
class FleetSessionAdvisorsTest {

    private final LocalSpace space = LocalSpace.builder("conversations", PeerIdentity.generate().agent("host"))
            .build();
    private final SpaceSessionRepository repository = new SpaceSessionRepository(space, Duration.ofHours(1));
    private final SessionService service = DefaultSessionService.builder().sessionRepository(repository)
            .defaultTimeToLive(Duration.ofHours(1)).build();

    @AfterEach
    void tearDown() {
        space.close();
    }

    private ChatClient chat(ScriptedChatModel model, ConversationIdResolver resolver) {
        return ChatClient.builder(model)
                .defaultAdvisors(new FleetSessionAdvisors(service, resolver, b -> { }).advisors()).build();
    }

    @Test
    void aResolvedSessionIsRememberedAcrossCallsAndLabelledWithItsTake() {
        ScriptedChatModel model = ScriptedChatModel.answering("noted");
        FakeTake take = new FakeTake();
        TakeContext context = take.context("researcher");
        TakeContext.bind(context);
        try {
            ChatClient chat = chat(model, ConversationIdResolver.of(
                    ai.badmonkey.agentspaces.springai.autoconfigure.AgentSpacesSpringAiProperties
                            .ConversationIdMode.TAKE));
            chat.prompt().user("first").call().content();
            chat.prompt().user("second").call().content();
        } finally {
            TakeContext.unbind();
        }

        assertThat(model.prompts.get(1).getInstructions()).extracting(Message::getText)
                .containsExactly("first", "noted", "second");
        String id = take.entryId().value();
        assertThat(repository.findEvents(id, EventFilter.all())).hasSize(4);
        Session session = repository.findById(id);
        assertThat(SessionAttributes.agentName(session)).isEqualTo(context.agent().encoded());
        assertThat(session.metadata()).containsEntry(FleetSessionAdvisors.TAKE_ATTRIBUTE, id);
    }

    @Test
    void aNamedSessionWinsAndAnUnplacedCallPassesThroughWithoutMemory() {
        ScriptedChatModel model = ScriptedChatModel.answering("ok");
        ChatClient chat = chat(model, Optional::empty);

        assertThat(chat.prompt().user("no memory").call().content()).isEqualTo("ok");
        assertThat(space.readAll(Template.of(ai.badmonkey.agentspaces.springai.model.wire.SessionRecord.class), 10))
                .isEmpty();

        chat.prompt().user("mine").advisors(a -> a.param(MemoryAdvisor.CONVERSATION_ID, "user-9")).call().content();
        assertThat(repository.findEvents("user-9", EventFilter.all())).extracting(e -> e.getMessage().getText())
                .containsExactly("mine", "ok");
    }

    @Test
    @SuppressWarnings("deprecation")
    void anF3ConversationIsReadOnceFromItsSnapshotAndRewrittenAsEvents() {
        List<Message> before = List.of(new UserMessage("plan the offsite"), new AssistantMessage("three steps"));
        space.write(new ConversationSnapshot("task-3", 4, WireMapping.toWire(before)), Lease.of(Duration.ofHours(1)));
        ScriptedChatModel model = ScriptedChatModel.answering("step one");

        chat(model, () -> Optional.of("task-3")).prompt().user("go on").call().content();

        assertThat(model.prompts.get(0).getInstructions()).extracting(Message::getText)
                .containsExactly("plan the offsite", "three steps", "go on");
        List<SessionEvent> events = repository.findEvents("task-3", EventFilter.all());
        assertThat(events).extracting(e -> e.getMessage().getText())
                .containsExactly("plan the offsite", "three steps", "go on", "step one");
        assertThat(events.get(0).getMetadata())
                .containsEntry(SpaceSessionRepository.MIGRATED_FROM, "ConversationSnapshot");
        assertThat(space.readAll(Template.of(ConversationSnapshot.class), 10)).as("snapshot retired").isEmpty();
    }

    @Test
    @SuppressWarnings("deprecation")
    void theFallbackCanBeTurnedOff() {
        space.write(new ConversationSnapshot("task-4", 1, WireMapping.toWire(List.of(new UserMessage("old")))),
                Lease.of(Duration.ofHours(1)));
        repository.snapshotFallback(false);
        repository.save(Session.builder().id("task-4").build());

        assertThat(repository.findEvents("task-4", EventFilter.all())).isEmpty();
    }
}
