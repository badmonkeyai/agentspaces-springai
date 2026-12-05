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

import ai.badmonkey.agentspaces.a2a.A2aActionBinding;
import ai.badmonkey.agentspaces.a2a.A2aGateway;
import ai.badmonkey.agentspaces.api.ad.AgentCard;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Disruption;
import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Option;
import org.a2aproject.sdk.A2A;
import org.a2aproject.sdk.client.transport.rest.RestTransport;
import org.a2aproject.sdk.client.transport.rest.RestTransportConfigBuilder;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.InteractionRequiredException;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.a2a.client.A2ARemoteAgent;
import org.springframework.ai.agent.checkpoint.CheckpointFeature;
import org.springframework.ai.agent.checkpoint.InMemoryCheckpointStore;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Conformance with the A2A Java SDK 1.4.0.Final through Spring AI Agent's own A2A client (srad/agentspaces-springai-
 * agent.md SAA-A-10, A-15): a served agent behind the gateway answers {@code A2ARemoteAgent} with its default
 * converters, asks for input and resumes when the client resumes, over JSON-RPC and over HTTP+JSON.
 */
class A2aConformanceTest {

    public record Question(String text) {
    }

    public record Answer(String text) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TcpFleet fleet = new TcpFleet();
    private A2aGateway gateway;
    private int port;

    @AfterEach
    void tearDown() throws Exception {
        if (gateway != null) {
            gateway.close();
        }
        fleet.close();
    }

    private void gateway(TcpFleet.Peer peer, String serving) throws Exception {
        gateway = new A2aGateway("fleet", "Acme", () -> peer.group().discovery().find(AgentCard.class, c -> true))
                .actionBinding(new A2aActionBinding(() -> peer.group().discovery().find(AgentCard.class, c -> true),
                        peer.group()::space, Lease.of(Duration.ofMinutes(5)), getClass().getClassLoader(),
                        InstantSource.system()).runProtocol(new A2aServedRuns()));
        port = gateway.start(0);
        await(() -> !peer.group().discovery().find(AgentCard.class,
                c -> c.agent().localName().equals(serving)).isEmpty(), Duration.ofSeconds(30));
    }

    private org.a2aproject.sdk.spec.AgentCard card(String serving) throws Exception {
        return A2A.getAgentCard("http://localhost:" + port + "/agents/" + serving, "", Map.of());
    }

    /** The card with only its HTTP+JSON interface, so the client speaks that binding. */
    private org.a2aproject.sdk.spec.AgentCard restOnly(org.a2aproject.sdk.spec.AgentCard card) {
        List<AgentInterface> rest = card.supportedInterfaces().stream()
                .filter(i -> "HTTP+JSON".equals(i.protocolBinding())).toList();
        assertThat(rest).as("the card offers HTTP+JSON").hasSize(1);
        return org.a2aproject.sdk.spec.AgentCard.builder(card).supportedInterfaces(rest).build();
    }

    private static Agent<Question, Answer> answering() {
        Graph<Question, Answer> graph = Graph.builder().inputType(Question.class).outputType(Answer.class)
                .build(g -> {
                    Node<Question, Answer> answer = Node.builder("answer").inputType(Question.class)
                            .outputType(Answer.class).action(q -> new Answer("a lease is time-bound: " + q.text()))
                            .build();
                    g.edge(g.start, answer);
                    g.edge(answer, g.end);
                });
        return GraphAgent.builder(graph).name("helper").build();
    }

    /** A data artifact as the record: the output converter the guide shows for typed results. */
    private static Option option(List<Artifact> artifacts, ExecutionContext context) {
        Object data = ((DataPart) artifacts.get(0).parts().get(0)).data();
        return JSON.convertValue(data, Option.class);
    }

    @Test
    @Timeout(120)
    void spring_ai_agents_default_converters_call_a_served_agent() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(answering(),
                AgentServing.of("helper", Question.class, Answer.class).withSpace("desk")));
        gateway(c, "helper");

        Agent<String, String> remote = A2ARemoteAgent.builder(card("helper")).inputType(String.class)
                .outputType(String.class).build();
        assertThat(remote.result("what is a lease?").output()).isEqualTo("a lease is time-bound: what is a lease?");
    }

    @Test
    @Timeout(120)
    void a_typed_call_asks_for_input_and_resumes_over_json_rpc() throws Exception {
        typedCallWithResume(false);
    }

    @Test
    @Timeout(120)
    void a_typed_call_asks_for_input_and_resumes_over_http_json() throws Exception {
        typedCallWithResume(true);
    }

    private void typedCallWithResume(boolean rest) throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(InterruptFlowTest.askingForACarrier("A"),
                AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")
                        .withLease(Duration.ofSeconds(5))));
        gateway(c, "disruption-desk");
        org.a2aproject.sdk.spec.AgentCard card = card("disruption-desk");

        var builder = A2ARemoteAgent.builder(rest ? restOnly(card) : card).inputType(Disruption.class)
                .outputConverter(Option.class, A2aConformanceTest::option)
                .enable(new CheckpointFeature(new InMemoryCheckpointStore()));
        if (rest) {
            builder.configureClient(client -> client.withTransport(RestTransport.class,
                    new RestTransportConfigBuilder()));
        }
        Agent<Disruption, Option> remote = builder.build();
        RunIdentification run = new RunIdentification("trip-77", "partner-run-" + rest);

        assertThatThrownBy(() -> remote.result(new Disruption("T1", "storm"), run))
                .isInstanceOfSatisfying(InteractionRequiredException.class,
                        e -> assertThat(String.valueOf(e.getPayload())).contains("Which carrier for T1?"));
        Option done = remote.resumeResult(run, new Option("T1", "partner")).output();
        assertThat(done).isEqualTo(new Option("T1", "partner confirmed by A"));
    }

    private static void await(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(50);
        }
    }
}
