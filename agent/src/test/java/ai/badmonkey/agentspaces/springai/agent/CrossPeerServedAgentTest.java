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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    /**
     * srad/springai-callback-updates.md SCU-C-04: a served agent that leaves finishes the run in hand, drops out of the
     * caller's discovery within a gossip round (its card is withdrawn, not left to lapse), and serves again on rejoin.
     */
    @Test
    @Timeout(120)
    void aServedAgentThatLeavesFinishesItsRunDropsOutOfDiscoveryAndRejoins() throws Exception {
        TcpFleet.Peer server = peer(0);
        TcpFleet.Peer caller = peer(server.port());
        FleetAgentServer agents = new FleetAgentServer(server.group());
        java.util.concurrent.CountDownLatch slowRunStarted = new java.util.concurrent.CountDownLatch(1);
        closing.add(agents.serve(agent("rail", d -> {
            if (d.trip().equals("SLOW")) {
                slowRunStarted.countDown();
                try {
                    Thread.sleep(800);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return d;
        }), AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")));
        FleetAgent<Disruption, Option> desk = deskAgent(caller, Duration.ofSeconds(30));
        assertThat(desk.result(new Disruption("T1", "storm")).output()).isEqualTo(new Option("T1", "rail for T1"));

        java.util.concurrent.atomic.AtomicReference<Option> slow = new java.util.concurrent.atomic.AtomicReference<>();
        Thread call = Thread.ofVirtual().start(() -> slow.set(desk.result(new Disruption("SLOW", "storm")).output()));
        assertThat(slowRunStarted.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();
        assertThat(agents.leave("disruption-desk", Duration.ofSeconds(20))).as("the run in hand finished in the drain").isTrue();
        call.join(Duration.ofSeconds(30));
        assertThat(slow.get()).isEqualTo(new Option("SLOW", "rail for SLOW"));
        assertThat(agents.isServing("disruption-desk")).isFalse();
        assertThat(agents.leaves()).isEqualTo(1);

        FleetAgents callerView = FleetAgents.over(caller.group(), caller.identity().peerId());
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!callerView.producing(Option.class).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        System.out.println("SCU-C-04 leave (drain + withdrawal) reached the caller in " + (System.nanoTime() - started) / 1_000_000 + " ms");
        assertThat(callerView.producing(Option.class)).as("the withdrawn card offers nothing to the caller").isEmpty();
        assertThatThrownBy(() -> agents.rejoin("no-such-serving")).isInstanceOf(IllegalStateException.class);

        started = System.nanoTime();
        closing.add(agents.rejoin("disruption-desk"));
        FleetAgent<Disruption, Option> again = deskAgent(caller, Duration.ofSeconds(30));
        System.out.println("SCU-C-04 rejoin reached the caller in " + (System.nanoTime() - started) / 1_000_000 + " ms");
        assertThat(again.result(new Disruption("T2", "strike")).output()).isEqualTo(new Option("T2", "rail for T2"));
        assertThat(agents.isServing("disruption-desk")).isTrue();
        assertThat(agents.rejoins()).isEqualTo(1);
        assertThatThrownBy(() -> agents.rejoin("disruption-desk")).as("still serving").isInstanceOf(IllegalStateException.class);
    }

    /**
     * srad/springai-callback-updates.md SCU-S-10: a step run again after a resume (attempt 2, same run and path, as a
     * re-run parallel node's branches are) uses the result its first attempt already received, so the remote agent is
     * not paid for twice.
     */
    @Test
    @Timeout(120)
    void aStepRunAgainAfterAResumeUsesTheEarlierAttemptsResult() throws Exception {
        TcpFleet.Peer server = peer(0);
        TcpFleet.Peer caller = peer(server.port());
        AtomicInteger railRuns = new AtomicInteger();
        closing.add(new FleetAgentServer(server.group()).serve(agent("rail", d -> {
            railRuns.incrementAndGet();
            return d;
        }), AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")));
        FleetAgent<Disruption, Option> rail = deskAgent(caller, Duration.ofSeconds(30));

        AtomicInteger attempt = new AtomicInteger(1);
        java.util.List<FleetCallEvent.Kind> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        org.springframework.ai.agent.Feature attempts = pipeline -> pipeline.installHook(new org.springframework.ai.agent.RunHook() {
            @Override
            public void onRunStart(org.springframework.ai.agent.ExecutionContext context) {
                context.setAttribute(FleetAgent.ATTEMPT, attempt.get()); // what a served run's resume sets
            }
        });
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> ask = org.springframework.ai.agent.graph.builtins.AgentNodes.subAgent("rail", rail);
                    g.edge(g.start, ask);
                    g.edge(ask, g.end);
                });
        Agent<Disruption, Option> outer = GraphAgent.builder(graph).name("outer").enable(attempts)
                .enable(pipeline -> pipeline.installListener(org.springframework.ai.agent.AgentListener.of(FleetCallEvent.class,
                        e -> calls.add(e.kind()))))
                .build();
        org.springframework.ai.agent.RunIdentification run = new org.springframework.ai.agent.RunIdentification("s-1", "run-reuse");

        assertThat(outer.result(new Disruption("T7", "storm"), run).output()).isEqualTo(new Option("T7", "rail for T7"));
        assertThat(railRuns).hasValue(1);
        assertThat(calls).contains(FleetCallEvent.Kind.WRITTEN).doesNotContain(FleetCallEvent.Kind.REUSED);

        calls.clear();
        attempt.set(2);
        assertThat(outer.result(new Disruption("T7", "storm"), run).output()).isEqualTo(new Option("T7", "rail for T7"));
        assertThat(railRuns).as("the second attempt used the first attempt's result").hasValue(1);
        assertThat(calls).contains(FleetCallEvent.Kind.REUSED).doesNotContain(FleetCallEvent.Kind.WRITTEN);

        // review finding 6: the same step with another input (a loop that drafts again) calls the agent again
        calls.clear();
        assertThat(outer.result(new Disruption("T9", "flood"), run).output()).isEqualTo(new Option("T9", "rail for T9"));
        assertThat(railRuns).as("another input: no reuse").hasValue(2);
        assertThat(calls).contains(FleetCallEvent.Kind.WRITTEN).doesNotContain(FleetCallEvent.Kind.REUSED);

        // another run's step is not this run's: it calls the agent
        assertThat(outer.result(new Disruption("T8", "storm"), new org.springframework.ai.agent.RunIdentification("s-1", "other"))
                .output()).isEqualTo(new Option("T8", "rail for T8"));
        assertThat(railRuns).hasValue(3);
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
