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
import ai.badmonkey.agentspaces.api.ad.GroupAdvertisement;
import ai.badmonkey.agentspaces.api.ad.PeerAdvertisement;
import ai.badmonkey.agentspaces.api.space.ConflictStrategyType;
import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.discovery.AdCache;
import ai.badmonkey.agentspaces.discovery.DiscoveryService;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.peering.membership.GroupMembership;
import ai.badmonkey.agentspaces.peering.node.GroupRuntime;
import ai.badmonkey.agentspaces.peering.node.PeerNode;
import ai.badmonkey.agentspaces.peering.transport.TcpTransport;
import ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Served agents and fleet agents across peers over TCP (srad/agentspaces-springai-agent.md SAA-S-03, S-05, C-01,
 * Q-REL-05): the card reaches the caller through discovery, the caller addresses the action by the card's own tag
 * ({@link FleetTarget#of}), and the input, its reply tag and the result cross replication. A replica that hangs stops
 * renewing its lease, and another replica takes the task.
 */
public class CrossPeerServedAgentTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    private final TcpFleet fleet = new TcpFleet();
    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : closing.reversed()) {
            c.close();
        }
        fleet.close();
    }

    private TcpFleet.Peer peer(int seedPort) throws Exception {
        return fleet.peer(seedPort);
    }

    private static Agent<Disruption, Option> agent(String carrier, Function<Disruption, Disruption> before) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> n = Node.builder("rebook").inputType(Disruption.class)
                            .outputType(Option.class)
                            .action(d -> new Option(before.apply(d).trip(), carrier + " for " + d.trip())).build();
                    g.edge(g.start, n);
                    g.edge(n, g.end);
                });
        return GraphAgent.builder(graph).name("rebook").description("Rebooks a disrupted trip").build();
    }

    private static FleetAgent<Disruption, Option> deskAgent(TcpFleet.Peer caller, Duration timeout) throws InterruptedException {
        FleetAgents fleet = FleetAgents.over(caller.group(), caller.identity().peerId()).timeout(timeout);
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (fleet.producing(Option.class).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(100); // the card travels by gossip
        }
        assertThat(fleet.producing(Option.class)).as("the served card reached the caller").isNotEmpty();
        return fleet.agent("disruption-desk", Disruption.class, Option.class);
    }

    @Test
    @Timeout(90)
    void aFleetAgentOnOnePeerCallsAServedAgentOnAnotherThroughItsCard() throws Exception {
        TcpFleet.Peer server = peer(0);
        TcpFleet.Peer caller = peer(server.port());
        AgentBinder.Bound served = new FleetAgentServer(server.group()).serve(agent("rail", d -> d),
                AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk"));
        closing.add(served);

        FleetAgent<Disruption, Option> desk = deskAgent(caller, Duration.ofSeconds(30));
        assertThat(desk.getDescription()).isEqualTo("Rebooks a disrupted trip"); // from the card
        assertThat(desk.result(new Disruption("T1", "storm")).output()).isEqualTo(new Option("T1", "rail for T1"));
        assertThat(desk.result(new Disruption("T2", "strike")).output()).isEqualTo(new Option("T2", "rail for T2"));
    }

    @Test
    @Timeout(120)
    void whenAReplicaHangsItsLeaseLapsesAndAnotherReplicaAnswers() throws Exception {
        TcpFleet.Peer hung = peer(0);
        TcpFleet.Peer healthy = peer(hung.port());
        TcpFleet.Peer caller = peer(hung.port());
        AtomicInteger hungRuns = new AtomicInteger();
        AtomicInteger healthyRuns = new AtomicInteger();
        AgentServing serving = AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(2));
        // The hung replica serves first and blocks in its one node, so it never renews.
        closing.add(new FleetAgentServer(hung.group()).serve(agent("hung", d -> {
            hungRuns.incrementAndGet();
            try {
                Thread.sleep(Duration.ofSeconds(60));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return d;
        }), serving));
        FleetAgent<Disruption, Option> desk = deskAgent(caller, Duration.ofSeconds(60));
        java.util.concurrent.atomic.AtomicReference<Option> answer = new java.util.concurrent.atomic.AtomicReference<>();
        Thread call = Thread.ofVirtual().start(() -> answer.set(desk.result(new Disruption("T3", "storm")).output()));
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (hungRuns.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(hungRuns).as("the first replica took the task").hasValue(1);
        // Now a healthy replica comes up; it takes the task once the hung one's lease lapses.
        closing.add(new FleetAgentServer(healthy.group()).serve(agent("healthy", d -> {
            healthyRuns.incrementAndGet();
            return d;
        }), serving));
        call.join(Duration.ofSeconds(60));
        assertThat(answer.get()).isEqualTo(new Option("T3", "healthy for T3"));
        assertThat(healthyRuns).hasValue(1);
    }
}
