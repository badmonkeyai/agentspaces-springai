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

import ai.badmonkey.agentspaces.springai.memory.SpaceSessionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.AbstractAgent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionContextPropagation;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.chatclient.ChatClientAgent;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.SessionService;
import org.springframework.core.ParameterizedTypeReference;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session memory on served agents over TCP (srad/agentspaces-springai-agent.md SAA-M-04): a served agent with
 * {@code session=entry} keeps a caller's conversation in the space's session log, so when the replica that answered
 * the first turn is gone, the second turn, on another replica, is answered with the whole conversation.
 */
class SessionFailoverTest {

    public record Ask(String text) {
    }

    public record Reply(String text) {
    }

    private final TcpFleet fleet = new TcpFleet();

    @AfterEach
    void tearDown() throws Exception {
        fleet.close();
    }

    /** A model that names its replica and records what it was shown. */
    static final class Recording implements ChatModel {
        final String replica;
        final List<List<String>> prompts = new CopyOnWriteArrayList<>();

        Recording(String replica) {
            this.replica = replica;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            List<String> texts = prompt.getInstructions().stream().map(Message::getText).toList();
            prompts.add(texts);
            return new ChatResponse(List.of(new Generation(new AssistantMessage(replica + " heard "
                    + texts.get(texts.size() - 1)))));
        }
    }

    /** The served agent: a record in, a chat turn on the run's conversation, a record out. */
    static final class Concierge extends AbstractAgent<Ask, Reply> {
        private final ChatClientAgent<String, String> chat;

        Concierge(ChatModel model) {
            super("concierge", "Answers travelers", ParameterizedTypeReference.forType(Ask.class),
                    ParameterizedTypeReference.forType(Reply.class), Map.of(), ExecutionPipeline.builder().build());
            this.chat = ChatClientAgent.of(ChatClient.create(model));
        }

        @Override
        protected Reply execute(Ask input, ExecutionContext context) {
            return new Reply(chat.nestedResult(input.text(), context, "chat", ExecutionContextPropagation.DELEGATED)
                    .output());
        }
    }

    private static SessionService sessions(TcpFleet.Peer peer) {
        return DefaultSessionService.builder()
                .sessionRepository(new SpaceSessionRepository(peer.checkpoints(), Duration.ofHours(1)))
                .defaultTimeToLive(Duration.ofHours(1)).build();
    }

    private static AgentServing serving() {
        return AgentServing.of("concierge", Ask.class, Reply.class).withSpace("desk").withLease(Duration.ofSeconds(5));
    }

    private static FleetAgent<Ask, Reply> caller(TcpFleet.Peer caller) throws InterruptedException {
        FleetAgents agents = FleetAgents.over(caller.group(), caller.identity().peerId())
                .timeout(Duration.ofSeconds(60));
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (agents.producing(Reply.class).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        return agents.agent("concierge", Ask.class, Reply.class);
    }

    @Test
    @Timeout(120)
    void theNextTurnOnAnotherReplicaHasTheWholeConversation() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer caller = fleet.peer(a.port());
        Recording onA = new Recording("A");
        AutoCloseable servingA = new FleetAgentServer(a.group()).sessions(sessions(a))
                .serve(new Concierge(onA), serving());

        FleetAgent<Ask, Reply> concierge = caller(caller).inSession("trip-42");
        assertThat(concierge.result(new Ask("my flight is cancelled")).output().text())
                .isEqualTo("A heard my flight is cancelled");

        servingA.close(); // the replica that answered is gone
        Recording onB = new Recording("B");
        fleet.closeLater(new FleetAgentServer(b.group()).sessions(sessions(b)).serve(new Concierge(onB), serving()));

        assertThat(concierge.result(new Ask("any seat tomorrow?")).output().text())
                .isEqualTo("B heard any seat tomorrow?");
        assertThat(onB.prompts.get(0)).containsExactly("my flight is cancelled", "A heard my flight is cancelled",
                "any seat tomorrow?");
    }

    @Test
    @Timeout(120)
    void callsWithoutASessionAreConversationsOfTheirOwn() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer caller = fleet.peer(a.port());
        Recording onA = new Recording("A");
        fleet.closeLater(new FleetAgentServer(a.group()).sessions(sessions(a)).serve(new Concierge(onA), serving()));

        FleetAgent<Ask, Reply> concierge = caller(caller);
        concierge.result(new Ask("first"));
        concierge.result(new Ask("second"));

        assertThat(onA.prompts.get(1)).containsExactly("second");
    }
}
