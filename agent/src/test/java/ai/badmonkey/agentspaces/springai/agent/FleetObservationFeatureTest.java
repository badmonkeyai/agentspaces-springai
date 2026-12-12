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
import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.api.observation.SpaceProcessContext;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.SelectionPolicy;
import org.springframework.ai.agent.chatclient.ChatClientAgent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** SAA-O-01, O-02, O-03: a served run's steps as observations under the take, usage attribution, the counters. */
public class FleetObservationFeatureTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    private final PeerIdentity identity = PeerIdentity.generate();
    private final LocalSpace desk = LocalSpace.builder("desk", identity.agent("host")).build();
    private final LocalSpace checkpoints = LocalSpace.builder("checkpoints", identity.agent("host")).build();
    private final AgentSpaces spaces = new AgentSpaces(identity, InstantSource.system());
    private final AgentSpaces.GroupContext group = spaces.register("g", GroupId.of("zObserve"), null, null)
            .space("desk", desk).space("checkpoints", checkpoints);
    private final List<Observation.Context> stopped = new CopyOnWriteArrayList<>();
    private final ObservationRegistry registry = ObservationRegistry.create();

    {
        registry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            @Override
            public void onStop(Observation.Context context) {
                stopped.add(context);
            }
        });
    }
    private final List<Boolean> takeSeenByModel = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        spaces.close();
        desk.close();
        checkpoints.close();
    }

    /** A chat model that answers and records whether the take was bound on the thread that called it. */
    private ChatModel model() {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                takeSeenByModel.add(TakeContext.current().isPresent());
                return new ChatResponse(List.of(new Generation(new AssistantMessage("rebook on rail"))));
            }
        };
    }

    /** prep, then two branches each asking a ChatClientAgent, the first answer winning, then wrap. */
    private Agent<Disruption, Option> desk() {
        // As in an application, the ChatClient observes into the same registry, so its span sits between the branch's
        // node and the model call.
        Agent<String, String> ask = ChatClientAgent.of(ChatClient.builder(model(), registry, null, null).build());
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, String> prep = Node.builder("prep").inputType(Disruption.class)
                            .outputType(String.class).action(d -> "options for " + d.trip()).build();
                    Node<String, String> options = AgentNodes.parallel("options",
                            List.of(AgentNodes.subAgent("rail", ask), AgentNodes.subAgent("air", ask)),
                            SelectionPolicy.<String>all(),
                            answers -> answers.stream().filter(Objects::nonNull).findFirst().orElseThrow(),
                            String.class);
                    Node<String, Option> wrap = Node.builder("wrap").inputType(String.class).outputType(Option.class)
                            .action(text -> new Option("T1", text)).build();
                    g.edge(g.start, prep);
                    g.edge(prep, options);
                    g.edge(options, wrap);
                    g.edge(wrap, g.end);
                });
        return GraphAgent.builder(graph).name("desk").description("desk").build();
    }

    @Test
    @Timeout(30)
    void aServedRunsStepsAreObservedUnderTheTakeAndCounted() throws Exception {
        group.binder().instrumentation(new TestInstrumentation(registry));
        FleetAgentServer server = new FleetAgentServer(group);
        AgentBinder.Bound served = server.serve(desk(), AgentServing.of("desk", Disruption.class, Option.class)
                .withSpace("desk"));
        try {
            FleetTarget target = new FleetTarget("desk", "desk", "desk_Disruption", "", Disruption.class, Option.class,
                    desk, desk, Map.of("aspace.action", "desk.desk"));
            Option answer = new FleetAgents(() -> List.of(target)).timeout(Duration.ofSeconds(20))
                    .agent("desk", Disruption.class, Option.class).result(new Disruption("T1", "storm")).output();
            assertThat(answer.carrier()).isEqualTo("rebook on rail");
        } finally {
            served.close();
        }

        List<Observation.Context> steps = stopped.stream().filter(c -> c instanceof AgentStepContext).toList();
        assertThat(steps).extracting(c -> ((AgentStepContext) c).kind() + ":" + ((AgentStepContext) c).step())
                .contains("node:prep", "node:options", "node:wrap")
                .anyMatch(s -> s.startsWith("model:"));
        assertThat(steps).allSatisfy(c -> {
            AgentStepContext step = (AgentStepContext) c;
            assertThat(step.serving()).isEqualTo("desk");
            assertThat(step.runId()).startsWith("desk:");
            assertThat(c.getParentObservation()).as(step.kind() + " " + step.step() + " has a parent").isNotNull();
            assertThat(root(c)).as("every step nests under the take's process observation")
                    .isInstanceOf(SpaceProcessContext.class);
        });
        // The branches' model calls ran off the take's thread, with the take bound for usage attribution (O-02).
        assertThat(takeSeenByModel).isNotEmpty().allMatch(Boolean::booleanValue);
        // O-03.
        assertThat(server.stats().runs()).isEqualTo(1);
        assertThat(server.stats().checkpointWrites()).isPositive();
        // Q-PERF-01: at most one checkpoint per completed node plus one per tool round.
        long nodes = steps.stream().filter(c -> ((AgentStepContext) c).kind().equals("node")).count();
        long toolRounds = steps.stream().filter(c -> ((AgentStepContext) c).kind().equals("tool")).count();
        assertThat(server.stats().checkpointWrites()).isLessThanOrEqualTo(nodes + toolRounds);
        assertThat(server.stats().failedAnswers()).isZero();
    }

    /**
     * srad/springai-callback-updates.md §10.15: a Spring context hands the instrumentation to the fleet at its earliest
     * lifecycle phase, after the agent is served. The served run's steps are still observed: the feature reads the
     * binder's instrumentation at each step, not when the agent was served.
     */
    @Test
    @Timeout(30)
    void anAgentServedBeforeTheInstrumentationArrivesIsStillObserved() throws Exception {
        FleetAgentServer server = new FleetAgentServer(group);
        AgentBinder.Bound served = server.serve(desk(), AgentServing.of("desk", Disruption.class, Option.class)
                .withSpace("desk"));
        group.binder().instrumentation(new TestInstrumentation(registry)); // after serve, as the hand-off does
        try {
            FleetTarget target = new FleetTarget("desk", "desk", "desk_Disruption", "", Disruption.class, Option.class,
                    desk, desk, Map.of("aspace.action", "desk.desk"));
            new FleetAgents(() -> List.of(target)).timeout(Duration.ofSeconds(20))
                    .agent("desk", Disruption.class, Option.class).result(new Disruption("T1", "storm"));
        } finally {
            served.close();
        }
        assertThat(stopped.stream().filter(c -> c instanceof AgentStepContext))
                .extracting(c -> ((AgentStepContext) c).kind() + ":" + ((AgentStepContext) c).step())
                .contains("node:prep", "node:options", "node:wrap");
    }

    private static Observation.ContextView root(Observation.ContextView context) {
        Observation.ContextView at = context;
        while (at.getParentObservation() != null) {
            at = at.getParentObservation().getContextView();
        }
        return at;
    }
}
