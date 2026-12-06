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

import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.measure.Measure;
import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Disruption;
import ai.badmonkey.agentspaces.springai.agent.InterruptFlowTest.Option;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cancelling a fleet call stops the served run that claimed it (srad/agentspaces-springai-agent.md SAA-C-04), with or
 * without checkpoints, and only the run's caller (or the serving's replicas) can cancel it.
 */
class FleetCancelTest {

    private final TcpFleet fleet = new TcpFleet();

    @AfterEach
    void tearDown() throws Exception {
        fleet.close();
    }

    /** A rail search that runs until it is stopped. */
    private static Agent<Disruption, Option> slowRail(CountDownLatch started, AtomicReference<String> runId,
                                                      AtomicBoolean stopped) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> search = Node.builder("search").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> {
                                runId.set("rail:" + TakeContext.current().orElseThrow().entryId());
                                started.countDown();
                                try {
                                    Thread.sleep(Duration.ofSeconds(90));
                                } catch (InterruptedException e) {
                                    stopped.set(true);
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException("stopped", e);
                                }
                                return new Option(d.trip(), "rail");
                            }).build();
                    g.edge(g.start, search);
                    g.edge(search, g.end);
                });
        return GraphAgent.builder(graph).name("rail").build();
    }

    @Test
    @Timeout(120)
    void cancellingAFleetCallStopsTheClaimedServedRunAndAStrangersCancelIsIgnored() throws Exception {
        TcpFleet.Peer server = fleet.peer(0);
        TcpFleet.Peer caller = fleet.peer(server.port());
        TcpFleet.Peer stranger = fleet.peer(server.port());
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<String> runId = new AtomicReference<>();
        AtomicBoolean stopped = new AtomicBoolean();
        FleetAgentServer onServer = new FleetAgentServer(server.group());
        fleet.closeLater(onServer.serve(slowRail(started, runId, stopped),
                AgentServing.of("rail", Disruption.class, Option.class).withSpace("desk").withCheckpoint(false)
                        .withLease(Duration.ofSeconds(30))));

        FleetAgents agents = FleetAgents.over(caller.group(), caller.identity().peerId())
                .timeout(Duration.ofSeconds(100));
        await(() -> !agents.producing(Option.class).isEmpty(), Duration.ofSeconds(30));
        CompletableFuture<Object> call = new CompletableFuture<>();
        Thread calling = Thread.ofVirtual().start(() -> {
            try {
                call.complete(agents.agent("rail", Disruption.class, Option.class)
                        .result(new Disruption("T1", "storm")).output());
            } catch (RuntimeException e) {
                call.complete(e);
            }
        });
        assertThat(started.await(30, TimeUnit.SECONDS)).as("the served run started").isTrue();

        // A member that did not call the run cannot cancel it.
        stranger.desk().write(new AgentCancel(runId.get(), "", "rail", "mallory"), Lease.of(Duration.ofMinutes(1)));
        await(() -> onServer.stats().refusedCancels() >= 1, Duration.ofSeconds(30));
        assertThat(stopped).as("a stranger's cancel is ignored").isFalse();

        // The caller's own cancel reaches the run that claimed its input.
        calling.interrupt();
        Measure.await("springai-agent.fleet-cancel.stop", Duration.ofSeconds(30), stopped::get);
        assertThat(call.get(30, TimeUnit.SECONDS)).isInstanceOf(RuntimeException.class);
        await(() -> !server.desk().readAll(ai.badmonkey.agentspaces.api.space.Template.of(AgentCanceled.class), 4)
                .isEmpty(), Duration.ofSeconds(30));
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
