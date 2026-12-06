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

import ai.badmonkey.agentspaces.agent.AgentBinder;
import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.spi.Authorizer;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import ai.badmonkey.agentspaces.springai.model.FleetChatModel;
import ai.badmonkey.agentspaces.springai.model.ModelCatalog;
import ai.badmonkey.agentspaces.springai.model.ModelRequestRouter;
import ai.badmonkey.agentspaces.springai.model.ModelServer;
import ai.badmonkey.agentspaces.springai.autoconfigure.AgentSpacesSpringAiProperties.RestartMode;
import ai.badmonkey.agentspaces.springai.model.StreamChunkingPolicy;
import ai.badmonkey.agentspaces.springai.model.StreamRestartPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Spring AI Agent served agent on a reasoning model (srad/reasoning-models.md RM-08): the agent's step runs a
 * Spring AI tool loop through the fleet model, whose model signs its thinking and, as Anthropic's Messages API does,
 * refuses a tool turn sent back without it. The call answers only if the signed thinking rides the loop, through Spring
 * AI 2.1's {@code AssistantMessage} and the fleet model's W2 reasoning parts.
 */
public class ReasoningServedAgentTest {

    public record Question(String text) {
    }

    public record Answer(String text) {
    }

    private static final Authorizer PERMIT_ALL = (peer, operation, scope) -> true;
    private static final OpaquePayload SIGNED = new OpaquePayload("anthropic", "signature", "sig-T1");

    /** A model that signs its thinking, calls one tool, and refuses a tool turn that comes back unsigned. */
    static final class SignedThinker implements ChatModel {
        final List<Prompt> prompts = new CopyOnWriteArrayList<>();

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            List<Message> in = prompt.getInstructions();
            Message last = in.get(in.size() - 1);
            ReasoningPart thinking = new ReasoningPart("look the fares up first", "", SIGNED, Map.of("provider", "anthropic"));
            if (last instanceof ToolResponseMessage results) {
                AssistantMessage turn = in.stream().filter(m -> m instanceof AssistantMessage a && a.hasToolCalls())
                        .map(AssistantMessage.class::cast).reduce((a, b) -> b).orElseThrow();
                boolean signed = turn.getReasoning().stream().anyMatch(r -> SIGNED.equals(r.payload()));
                if (!signed) {
                    throw new IllegalStateException("400: messages.1.content.0.type: Expected `thinking` or `redacted_thinking`,"
                            + " but found `tool_use`");
                }
                return new ChatResponse(List.of(new Generation(AssistantMessage.builder().reasoning(thinking)
                        .content("The rail fare, " + results.getResponses().get(0).responseData() + ", is the cheapest").build())));
            }
            return new ChatResponse(List.of(new Generation(AssistantMessage.builder().reasoning(thinking).content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "railFare", "{}"))).build())));
        }
    }

    /** The served agent's tool. */
    public static final class Fares {
        @Tool(description = "The rail fare for the trip")
        public String railFare() {
            return "88";
        }
    }

    private final PeerIdentity identity = PeerIdentity.generate();
    private final LocalSpace models = LocalSpace.builder("model-requests", identity.agent("host")).sweepEvery(Duration.ofMillis(50)).build();
    private final LocalSpace desk = LocalSpace.builder("desk", identity.agent("host")).build();
    private final SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();
    private final AgentSpaces spaces = new AgentSpaces(identity, InstantSource.system());
    private final AgentSpaces.GroupContext group = spaces.register("g", GroupId.of("zReason"), null, null).space("desk", desk);
    private ModelServer server;
    private AgentBinder.Bound bound;

    @AfterEach
    void tearDown() {
        if (bound != null) {
            bound.close();
        }
        if (server != null) {
            server.stop();
        }
        spaces.close();
        desk.close();
        models.close();
        scheduler.close();
    }

    private static Agent<Question, Answer> advisor(ChatModel model) {
        ChatClient chat = ChatClient.builder(model).defaultTools(new Fares()).build();
        Graph<Question, Answer> graph = Graph.builder().inputType(Question.class).outputType(Answer.class).build(g -> {
            Node<Question, Answer> advise = Node.builder("advise").inputType(Question.class).outputType(Answer.class)
                    .action(q -> new Answer(chat.prompt().user(q.text()).call().content())).build();
            g.edge(g.start, advise);
            g.edge(advise, g.end);
        });
        return GraphAgent.builder(graph).name("advisor").description("Advises on fares").build();
    }

    @Test
    @Timeout(60)
    void aServedAgentsToolLoopCarriesTheModelsSignedThinking() {
        SignedThinker thinker = new SignedThinker();
        server = new ModelServer(models, ModelCatalog.of(List.of("thinker"), Map.of("provider", thinker), Map.of()),
                ModelRequestRouter.byModel(), StreamChunkingPolicy.of(Duration.ofMillis(20), 1), scheduler, "peer:server",
                new ModelServer.Settings(Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(1), 1));
        server.start();
        FleetChatModel fleetModel = new FleetChatModel(models, PERMIT_ALL, "peer:advisor", "thinker", Duration.ofSeconds(20),
                StreamRestartPolicy.of(RestartMode.FAIL), scheduler, io.micrometer.observation.ObservationRegistry.NOOP);
        bound = new FleetAgentServer(group).serve(advisor(fleetModel), AgentServing.of("advisor", Question.class, Answer.class)
                .withSpace("desk").withCheckpoint(false).withLease(Duration.ofSeconds(30)));

        FleetTarget target = new FleetTarget("advisor", "advisor", "advisor_Question", "", Question.class, Answer.class, desk, desk,
                Map.of("aspace.action", "advisor.advisor"));
        FleetAgent<Question, Answer> caller = new FleetAgents(() -> List.of(target)).timeout(Duration.ofSeconds(30))
                .agent("advisor", Question.class, Answer.class);

        Answer answer = caller.result(new Question("Which fare is cheapest?")).output();
        assertThat(answer.text()).isEqualTo("The rail fare, 88, is the cheapest");
        assertThat(thinker.prompts).as("the tool call, then the turn with its result").hasSize(2);
        AssistantMessage replayed = thinker.prompts.get(1).getInstructions().stream()
                .filter(m -> m instanceof AssistantMessage a && a.hasToolCalls()).map(AssistantMessage.class::cast)
                .findFirst().orElseThrow();
        assertThat(replayed.getReasoning()).singleElement().satisfies(r -> {
            assertThat(r.payload()).isEqualTo(SIGNED);
            assertThat(r.text()).isEqualTo("look the fares up first");
        });
    }
}
