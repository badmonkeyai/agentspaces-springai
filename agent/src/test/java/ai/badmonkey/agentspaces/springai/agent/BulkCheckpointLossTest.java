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

import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.Template;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SAA-Q-REL-03 over TCP with the content swarm (srad/agentspaces-springai-agent.md §10.15): the checkpoint space
 * escalates large bodies to the swarm, the replica that wrote the run's checkpoint stops before any other peer fetched
 * its pieces, and the replica that takes the run over sees the checkpoint's inline head but never its body. It waits up
 * to the load wait, lets the take lapse, and after {@code serve.max-attempts} lapses restarts the run from its input
 * with a WARN naming it. Before the head, the body's absence read as no checkpoint at all, and the run restarted at
 * once without a word.
 */
public class BulkCheckpointLossTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    /** Bodies above this go to the swarm; triage's output alone is over it. */
    private static final long BULK_ABOVE = 4_096;

    private final TcpFleet fleet = new TcpFleet();
    private final AtomicInteger triageRuns = new AtomicInteger();
    private final CountDownLatch hungInOptions = new CountDownLatch(1);
    private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
    private final Logger serverLog = Logger.getLogger(FleetAgentServer.class.getName());
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(record);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @AfterEach
    void tearDown() throws Exception {
        serverLog.removeHandler(capture);
        fleet.close();
    }

    /** triage, whose output is large, then options, where the first replica hangs. */
    private Agent<Disruption, Option> desk(String carrier, boolean hang) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> triage = Node.builder("triage").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> {
                                triageRuns.incrementAndGet();
                                return new Disruption(d.trip(), d.cause() + " " + "notes ".repeat(4_000));
                            }).build();
                    Node<Disruption, Option> options = Node.builder("options").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> {
                                if (hang) {
                                    hungInOptions.countDown();
                                    try {
                                        Thread.sleep(Duration.ofSeconds(60));
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        throw new IllegalStateException("stopped", e);
                                    }
                                }
                                return new Option(d.trip(), carrier);
                            }).build();
                    g.edge(g.start, triage);
                    g.edge(triage, options);
                    g.edge(options, g.end);
                });
        return GraphAgent.builder(graph).name("desk").description("Rebooks a disrupted trip").build();
    }

    private static AgentServing serving() {
        return AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(3)).withMaxAttempts(2);
    }

    @Test
    @Timeout(180)
    void aCheckpointWhoseBodyNeverArrivesLapsesThenTheRunRestartsFromItsInputWithAWarning() throws Exception {
        serverLog.addHandler(capture);
        TcpFleet.Peer a = fleet.peer(0, BULK_ABOVE);
        TcpFleet.Peer b = fleet.peer(a.port(), BULK_ABOVE);
        TcpFleet.Peer caller = fleet.peer(a.port());
        AutoCloseable first = new FleetAgentServer(a.group()).serve(desk("A", true), serving());

        FleetAgents agents = FleetAgents.over(caller.group(), caller.identity().peerId()).timeout(Duration.ofSeconds(90));
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (agents.producing(Option.class).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        FleetAgent<Disruption, Option> desk = agents.agent("disruption-desk", Disruption.class, Option.class);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread call = Thread.ofVirtual().start(() -> {
            try {
                outcome.set(desk.result(new Disruption("T1", "storm")).output());
            } catch (RuntimeException e) {
                outcome.set(e);
            }
        });
        assertThat(hungInOptions.await(30, TimeUnit.SECONDS)).as("the first replica reached options").isTrue();

        // The triage checkpoint went to the swarm: its record names a content root, held by the first replica alone.
        List<Space.Entry<AgentCheckpoint>> written = a.checkpoints()
                .readAllEntries(Template.of(AgentCheckpoint.class), 10);
        assertThat(written).hasSize(1);
        String runId = written.get(0).value().runId();
        assertThat(a.checkpoints().recordOf(written.get(0).entryId()).orElseThrow().payloadRef())
                .as("escalated to the content swarm").startsWith("bafkrei");
        // The second replica has the head, which travels inline, before the first stops.
        deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (b.checkpoints().readAll(Template.of(AgentCheckpointHead.class), 10).isEmpty()
                && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(b.checkpoints().readAll(Template.of(AgentCheckpointHead.class), 10))
                .extracting(AgentCheckpointHead::seq).containsExactly(1L);

        // The only holder stops; the run's take lapses on its own lease.
        first.close();
        a.close();

        FleetAgentServer second = new FleetAgentServer(b.group());
        fleet.closeLater(second.serve(desk("B", false), serving()));
        call.join(Duration.ofSeconds(120));

        assertThat(outcome.get()).as("the run finished on the second replica").isEqualTo(new Option("T1", "B"));
        assertThat(second.stats().unavailableCheckpoints())
                .as("two loads waited out the load wait: one lapse, then the give-up").isEqualTo(2);
        assertThat(second.stats().resumes()).as("nothing to resume from").isZero();
        assertThat(triageRuns).as("triage ran again: the run restarted from its input").hasValue(2);
        assertThat(warnings).extracting(LogRecord::getMessage)
                .anySatisfy(m -> assertThat(m).contains(runId).contains("has not arrived").contains("attempt 1 of 2"))
                .anySatisfy(m -> assertThat(m).contains(runId).contains("never arrived in 2 attempts")
                        .contains("restarting from its input"));
    }
}
