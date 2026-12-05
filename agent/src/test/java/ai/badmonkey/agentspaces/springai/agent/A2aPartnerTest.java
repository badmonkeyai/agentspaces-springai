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

import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Disruption;
import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Option;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Part;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.SelectionPolicy;
import org.springframework.ai.agent.a2a.client.A2ARemoteAgent;
import org.springframework.ai.agent.a2a.server.AgentExecutorAdapter;
import org.springframework.ai.agent.a2a.server.ConvertingAgent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.core.ParameterizedTypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SAA-A-11 (srad/agentspaces-springai-agent.md): Spring AI Agent's {@code A2ARemoteAgent} calls a partner outside the
 * fleet, served by Spring AI Agent's {@code AgentExecutorAdapter} on the A2A SDK, as a node beside a fleet agent in one
 * graph; and a partner that answers with a message and no artifact, read by the output converter the guide shows.
 */
class A2aPartnerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TcpFleet fleet = new TcpFleet();
    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : closing) {
            c.close();
        }
        fleet.close();
    }

    /** A Spring AI Agent agent, served over A2A by the SDK through SAA's adapter. */
    private static Agent<Disruption, Option> flights() {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> offer = Node.builder("offer").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> new Option(d.trip(), "partner flight UA9"))
                            .build();
                    g.edge(g.start, offer);
                    g.edge(offer, g.end);
                });
        return GraphAgent.builder(graph).name("flights").build();
    }

    private static Agent<Disruption, Option> rail() {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> offer = Node.builder("offer").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> new Option(d.trip(), "fleet rail ICE 578"))
                            .build();
                    g.edge(g.start, offer);
                    g.edge(offer, g.end);
                });
        return GraphAgent.builder(graph).name("rail").build();
    }

    @Test
    @Timeout(120)
    void aPartnersSaaServerAndAFleetAgentAreBranchesOfOneGraph() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(rail(),
                AgentServing.of("rail", Disruption.class, Option.class).withSpace("desk")));

        // The partner: SAA's ConvertingAgent and AgentExecutorAdapter on the A2A SDK, data parts both ways.
        Agent<List<Part<?>>, List<Artifact>> converting = ConvertingAgent.builder(flights()).name("flights")
                .inputConverter((parts, ctx) -> JSON.convertValue(((DataPart) parts.get(0)).data(), Disruption.class))
                .outputConverter((option, ctx) -> List.of(Artifact.builder().artifactId(UUID.randomUUID().toString())
                        .parts(new DataPart(JSON.convertValue(option, Map.class))).build()))
                .build();
        SdkA2aPartner partner = SdkA2aPartner.start("flights", new AgentExecutorAdapter(converting));
        closing.add(partner);

        Agent<Disruption, Option> remote = A2ARemoteAgent.builder(partner.card()).inputType(Disruption.class)
                .outputConverter(Option.class, (artifacts, ctx) ->
                        JSON.convertValue(((DataPart) artifacts.get(0).parts().get(0)).data(), Option.class))
                .build();
        FleetAgents agents = FleetAgents.over(c.group(), c.identity().peerId()).timeout(Duration.ofSeconds(60));
        await(() -> !agents.producing(Option.class).isEmpty(), Duration.ofSeconds(30));
        Agent<Disruption, Option> fleetRail = agents.agent("rail", Disruption.class, Option.class);

        Graph<Disruption, String> graph = Graph.builder().inputType(Disruption.class).outputType(String.class)
                .build(g -> {
                    Node<Disruption, List<Option>> options = AgentNodes.parallel("options",
                            List.of(AgentNodes.subAgent("flights", remote), AgentNodes.subAgent("rail", fleetRail)),
                            SelectionPolicy.all());
                    Node<List<Option>, String> list = Node.builder("list")
                            .inputType(new ParameterizedTypeReference<List<Option>>() { }).outputType(String.class)
                            .action(all -> String.join(", ", all.stream().map(Option::carrier).sorted().toList()))
                            .build();
                    g.edge(g.start, options);
                    g.edge(options, list);
                    g.edge(list, g.end);
                });
        Agent<Disruption, String> desk = GraphAgent.builder(graph).name("desk").build();

        assertThat(desk.result(new Disruption("T1", "storm")).output())
                .isEqualTo("fleet rail ICE 578, partner flight UA9");
    }

    @Test
    @Timeout(60)
    void aPartnerThatAnswersWithAMessageIsReadFromTheConversation() throws Exception {
        SdkA2aPartner partner = SdkA2aPartner.start("advice", (context, emitter) ->
                emitter.sendMessage("Take the ICE 578 at 14:05"));
        closing.add(partner);

        Agent<String, String> advice = A2ARemoteAgent.builder(partner.card()).inputType(String.class)
                .outputConverter(String.class, A2aPartnerTest::textOf).build();

        assertThat(advice.result("LH400 is cancelled").output()).isEqualTo("Take the ICE 578 at 14:05");
    }

    /**
     * The output converter for a partner that may answer with a message: with no artifact, the answer is the last
     * agent message, which the client added to the run's conversation.
     */
    static String textOf(List<Artifact> artifacts, ExecutionContext context) {
        if (!artifacts.isEmpty()) {
            return ((org.a2aproject.sdk.spec.TextPart) artifacts.get(0).parts().get(0)).text();
        }
        List<Message> messages = context.getConversation().getMessages();
        return messages.stream().filter(AssistantMessage.class::isInstance).reduce((first, last) -> last)
                .map(Message::getText).orElseThrow(() -> new IllegalStateException("the partner did not answer"));
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(50);
        }
    }
}
