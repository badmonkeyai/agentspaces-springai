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
import ai.badmonkey.agentspaces.api.ad.AssetCard;
import ai.badmonkey.agentspaces.api.security.BearerAuthenticator;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Disruption;
import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Option;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Served agents through the A2A gateway over TCP (srad/agentspaces-springai-agent.md §3.10, SAA-A-02 to A-09): a
 * partner sends the agent's own record and gets a typed artifact; a run that asks its caller is
 * {@code input-required} and the caller's follow-up resumes it; a run that asks a desk stays {@code working} and the
 * partner cannot answer it; and cancel stops a running and a waiting run alike.
 */
class A2aServedAgentTest {

    private static final String SERVING = "disruption-desk";

    private final TcpFleet fleet = new TcpFleet();
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final CountDownLatch hung = new CountDownLatch(1);
    private A2aGateway gateway;
    private int port;

    @AfterEach
    void tearDown() throws Exception {
        if (gateway != null) {
            gateway.close();
        }
        fleet.close();
    }

    /** The gateway on the partner-facing peer: typed actions over that peer's view of the fleet. */
    private void gateway(TcpFleet.Peer peer) throws Exception {
        gateway = new A2aGateway("fleet", "Acme", () -> peer.group().discovery().find(AgentCard.class, c -> true))
                .actionBinding(new A2aActionBinding(() -> peer.group().discovery().find(AgentCard.class, c -> true),
                        peer.group()::space, Lease.of(Duration.ofMinutes(5)), getClass().getClassLoader(),
                        InstantSource.system()).runProtocol(new A2aServedRuns()))
                .bearer(token -> Optional.of(new BearerAuthenticator.Principal(token, Set.of())));
        port = gateway.start(0);
        await(() -> !peer.group().discovery().find(AgentCard.class,
                c -> c.agent().localName().equals(SERVING)).isEmpty(), Duration.ofSeconds(30));
    }

    private JsonNode rpc(String caller, String method, String params) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/agents/" + SERVING))
                .header("A2A-Version", "1.0").header("Authorization", "Bearer " + caller)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"jsonrpc":"2.0","id":1,"method":"%s","params":%s}""".formatted(method, params))).build();
        return json.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
    }

    private static String send(String data, String extra) {
        return """
                {"message":{"role":"ROLE_USER","messageId":"%s","parts":[{"data":%s}]%s},
                "configuration":{"returnImmediately":true}}"""
                .formatted(java.util.UUID.randomUUID(), data, extra);
    }

    private JsonNode awaitState(String caller, String taskId, String state) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        JsonNode task = null;
        while (System.nanoTime() < deadline) {
            task = rpc(caller, "GetTask", "{\"id\":\"" + taskId + "\"}").path("result");
            if (task.path("status").path("state").asText().equals(state)) {
                return task;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("task " + taskId + " never reached " + state + "; last: " + task);
    }

    private static AgentServing serving() {
        return AgentServing.of(SERVING, Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(5));
    }

    /** triage, then a step that hangs until interrupted, as a long model call would. */
    private Agent<Disruption, Option> slow() {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> triage = Node.builder("triage").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> d).build();
                    Node<Disruption, Option> search = Node.builder("search").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> {
                                hung.countDown();
                                try {
                                    Thread.sleep(Duration.ofSeconds(60));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException("cancelled", e);
                                }
                                return new Option(d.trip(), "late");
                            }).build();
                    g.edge(g.start, triage);
                    g.edge(triage, search);
                    g.edge(search, g.end);
                });
        return GraphAgent.builder(graph).name("desk").build();
    }

    @Test
    @Timeout(120)
    void aCallerAnswersAnInputRequiredTaskAndGetsATypedArtifact() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(InterruptFlowTest.askingForACarrier("A"), serving()));
        gateway(c);

        JsonNode sent = rpc("ana", "SendMessage", send("{\"trip\":\"T1\",\"cause\":\"storm\"}",
                ",\"contextId\":\"trip-42\""));
        String taskId = sent.path("result").path("task").path("id").asText();
        JsonNode waiting = awaitState("ana", taskId, "TASK_STATE_INPUT_REQUIRED");
        JsonNode question = waiting.path("status").path("message").path("parts").get(0);
        assertThat(question.path("text").asText()).isEqualTo("Which carrier for T1?");
        assertThat(question.path("metadata").path("agentspaces.answerType").asText()).isEqualTo(Option.class.getName());
        assertThat(waiting.path("contextId").asText()).isEqualTo("trip-42");

        assertThat(rpc("bob", "SendMessage", send("{\"trip\":\"T1\",\"carrier\":\"mallory\"}",
                ",\"taskId\":\"" + taskId + "\"")).path("error").path("code").asInt()).isEqualTo(-32001);
        // A wrong answer is refused, and the task asks again instead of failing (audit 2026-12-05).
        rpc("ana", "SendMessage", send("{\"airline\":42}", ",\"taskId\":\"" + taskId + "\""));
        awaitState("ana", taskId, "TASK_STATE_INPUT_REQUIRED");
        rpc("ana", "SendMessage", send("{\"trip\":\"T1\",\"carrier\":\"partner\"}", ",\"taskId\":\"" + taskId + "\""));

        JsonNode done = awaitState("ana", taskId, "TASK_STATE_COMPLETED");
        JsonNode parts = done.path("artifacts").get(0).path("parts");
        assertThat(parts).hasSize(1);
        assertThat(parts.get(0).path("data").path("carrier").asText()).isEqualTo("partner confirmed by A");
    }

    @Test
    @Timeout(120)
    void aRunThatOnlyADeskMayAnswerStaysWorkingAndThePartnerCannotApproveIt() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer d = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        AssetCard card = InterruptFlowTest.desk(d);
        await(() -> !a.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty(),
                Duration.ofSeconds(30));
        fleet.closeLater(new FleetAgentServer(a.group()).serve(InterruptFlowTest.approvingAProposal(),
                serving().withInterruptDesk(card.id(), null)));
        gateway(c);

        String taskId = rpc("ana", "SendMessage", send("{\"trip\":\"T2\",\"cause\":\"strike\"}", ""))
                .path("result").path("task").path("id").asText();
        var ask = InterruptFlowTest.takeAsk(d);
        assertThat(ask.entry().params().get("onBehalfOf")).as("the desk sees who asked").isEqualTo("ana");
        JsonNode waiting = awaitState("ana", taskId, "TASK_STATE_WORKING");
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!waiting.path("status").path("message").path("parts").path(0).path("text").asText()
                .startsWith("waiting for approval") && System.nanoTime() < deadline) {
            waiting = rpc("ana", "GetTask", "{\"id\":\"" + taskId + "\"}").path("result");
        }
        assertThat(waiting.path("status").path("message").path("parts").get(0).path("text").asText())
                .startsWith("waiting for approval at " + card.id());
        assertThat(rpc("ana", "SendMessage", send("{\"trip\":\"T2\",\"carrier\":\"partner\"}",
                ",\"taskId\":\"" + taskId + "\"")).path("error").path("message").asText()).contains("not waiting");

        InterruptFlowTest.decide(d, ask, "approved", "ok");
        JsonNode done = awaitState("ana", taskId, "TASK_STATE_COMPLETED");
        assertThat(done.path("artifacts").get(0).path("parts").get(0).path("data").path("carrier").asText())
                .isEqualTo("partner booked");
    }

    @Test
    @Timeout(120)
    void cancelStopsARunningRunAndAWaitingOne() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        AutoCloseable slowServing = new FleetAgentServer(a.group()).serve(slow(), serving());
        gateway(c);

        String running = rpc("ana", "SendMessage", send("{\"trip\":\"T3\",\"cause\":\"fog\"}", ""))
                .path("result").path("task").path("id").asText();
        assertThat(hung.await(30, TimeUnit.SECONDS)).isTrue();
        rpc("ana", "CancelTask", "{\"id\":\"" + running + "\"}");
        JsonNode canceled = awaitState("ana", running, "TASK_STATE_CANCELED");
        assertThat(canceled.path("status").path("message").path("parts").get(0).path("text").asText())
                .isEqualTo("canceled by ana");
        slowServing.close();

        fleet.closeLater(new FleetAgentServer(a.group()).serve(InterruptFlowTest.askingForACarrier("A"), serving()));
        String waiting = rpc("ana", "SendMessage", send("{\"trip\":\"T4\",\"cause\":\"fog\"}", ""))
                .path("result").path("task").path("id").asText();
        awaitState("ana", waiting, "TASK_STATE_INPUT_REQUIRED");
        rpc("ana", "CancelTask", "{\"id\":\"" + waiting + "\"}");
        awaitState("ana", waiting, "TASK_STATE_CANCELED");
        await(() -> c.checkpoints().readAll(Template.of(AgentCheckpoint.class), 10).isEmpty()
                && c.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).isEmpty(), Duration.ofSeconds(30));
    }

    @Test
    @Timeout(120)
    void everyTransitionStreamsInputRequiredAndTheResumeIncluded() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(InterruptFlowTest.askingForACarrier("A"), serving()));
        gateway(c);

        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/agents/" + SERVING))
                .header("A2A-Version", "1.0").header("Authorization", "Bearer ana")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"jsonrpc":"2.0","id":1,"method":"SendStreamingMessage","params":%s}"""
                        .formatted(send("{\"trip\":\"T5\",\"cause\":\"storm\"}", "")))).build();
        HttpResponse<java.io.InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        List<String> states = new ArrayList<>();
        String taskId = null;
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                if (!line.startsWith("data: ")) {
                    continue;
                }
                JsonNode result = json.readTree(line.substring(6)).path("result");
                JsonNode status = result.has("task") ? result.path("task").path("status")
                        : result.path("statusUpdate").path("status");
                if (taskId == null) {
                    taskId = result.path("task").path("id").asText();
                }
                if (!status.isMissingNode()) {
                    states.add(status.path("state").asText());
                }
                if ("TASK_STATE_INPUT_REQUIRED".equals(status.path("state").asText())) {
                    rpc("ana", "SendMessage", send("{\"trip\":\"T5\",\"carrier\":\"own\"}",
                            ",\"taskId\":\"" + taskId + "\""));
                }
                if ("TASK_STATE_COMPLETED".equals(status.path("state").asText())) {
                    break;
                }
            }
        }
        assertThat(states).containsSubsequence("TASK_STATE_INPUT_REQUIRED", "TASK_STATE_WORKING",
                "TASK_STATE_COMPLETED");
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
