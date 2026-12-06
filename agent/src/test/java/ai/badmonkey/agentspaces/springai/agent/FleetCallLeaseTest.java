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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A served run holds its take while a fleet call inside it waits for the fleet (audit 2026-12-05): with a lease
 * shorter than the remote work (10 s against 24 s), the run is not taken over by another replica, so the remote action runs once.
 */
class FleetCallLeaseTest {

    private final TcpFleet fleet = new TcpFleet();

    @AfterEach
    void tearDown() throws Exception {
        fleet.close();
    }

    private static Agent<Disruption, Option> slowRail(AtomicInteger runs) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> offer = Node.builder("offer").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> {
                                runs.incrementAndGet();
                                try {
                                    Thread.sleep(24_000); // the remote work outlasts two of the caller's leases
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                return new Option(d.trip(), "rail");
                            }).build();
                    g.edge(g.start, offer);
                    g.edge(offer, g.end);
                });
        return GraphAgent.builder(graph).name("rail").build();
    }

    private static Agent<Disruption, Option> desk(FleetAgents fleet) {
        Agent<Disruption, Option> rail = fleet.agent("rail", Disruption.class, Option.class);
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> ask = AgentNodes.subAgent("rail", rail);
                    g.edge(g.start, ask);
                    g.edge(ask, g.end);
                });
        return GraphAgent.builder(graph).name("desk").build();
    }

    @Test
    @Timeout(120)
    void aServedRunWaitingOnAFleetCallKeepsItsTake() throws Exception {
        TcpFleet.Peer r1 = fleet.peer(0);
        TcpFleet.Peer r2 = fleet.peer(r1.port());
        TcpFleet.Peer a = fleet.peer(r1.port());
        TcpFleet.Peer b = fleet.peer(r1.port());
        TcpFleet.Peer c = fleet.peer(r1.port());
        AtomicInteger railRuns = new AtomicInteger();
        AgentServing rail = AgentServing.of("rail", Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(30));
        fleet.closeLater(new FleetAgentServer(r1.group()).serve(slowRail(railRuns), rail));
        fleet.closeLater(new FleetAgentServer(r2.group()).serve(slowRail(railRuns), rail));

        AgentServing outer = AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(10)); // renewed every 3.3 s: a renewal can reach the other replica late
        for (TcpFleet.Peer replica : new TcpFleet.Peer[] {a, b}) {
            FleetAgents agents = FleetAgents.over(replica.group(), replica.identity().peerId())
                    .timeout(Duration.ofSeconds(60));
            await(() -> !agents.producing(Option.class).isEmpty(), Duration.ofSeconds(30));
            fleet.closeLater(new FleetAgentServer(replica.group()).serve(desk(agents), outer));
        }

        FleetAgents callers = FleetAgents.over(c.group(), c.identity().peerId()).timeout(Duration.ofSeconds(60));
        await(() -> !c.group().discovery().find(ai.badmonkey.agentspaces.api.ad.AgentCard.class,
                card -> card.agent().localName().equals("disruption-desk")).isEmpty(), Duration.ofSeconds(30));
        Option answer = callers.agent("disruption-desk", Disruption.class, Option.class)
                .result(new Disruption("T1", "storm")).output();

        assertThat(answer).isEqualTo(new Option("T1", "rail"));
        assertThat(railRuns.get()).as("the rail action ran once: the outer run kept its take while waiting")
                .isEqualTo(1);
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
