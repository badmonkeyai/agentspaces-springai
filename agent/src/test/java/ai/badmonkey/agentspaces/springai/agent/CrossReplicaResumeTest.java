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

import ai.badmonkey.agentspaces.api.space.Template;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cross-replica resume over TCP (srad/agentspaces-springai-agent.md SAA-K-05, K-06, K-09, Q-REL-01, Q-REL-07): a run
 * whose replica stops after a completed step continues on another replica from the step after it; a backwards-
 * compatible newer build continues it too; an incompatible build lapses, and the run ends with {@link AgentFailed}
 * after the configured lapses, never restarted from its input.
 */
public class CrossReplicaResumeTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    private final TcpFleet fleet = new TcpFleet();
    private final AtomicInteger triageRuns = new AtomicInteger();
    private final CountDownLatch hungInOptions = new CountDownLatch(1);

    @AfterEach
    void tearDown() throws Exception {
        fleet.close();
    }

    /**
     * triage, then options, then (in a newer shape) audit. A hanging build blocks in options without renewing,
     * as a crashed or wedged process would.
     */
    private Agent<Disruption, Option> desk(String carrier, boolean hang, boolean withAudit) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> triage = Node.builder("triage").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> {
                                triageRuns.incrementAndGet();
                                return d;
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
                    if (withAudit) {
                        Node<Option, Option> audit = Node.builder("audit").inputType(Option.class)
                                .outputType(Option.class).action(o -> new Option(o.trip(), o.carrier() + "+audited"))
                                .build();
                        g.edge(options, audit);
                        g.edge(audit, g.end);
                    } else {
                        g.edge(options, g.end);
                    }
                });
        return GraphAgent.builder(graph).name("desk").description("Rebooks a disrupted trip").build();
    }

    /** triage, enrich, then options, where the first replica hangs. */
    private Agent<Disruption, Option> threeSteps(String carrier, boolean hang, AtomicInteger enrichRuns) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> triage = Node.builder("triage").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> {
                                triageRuns.incrementAndGet();
                                return d;
                            }).build();
                    Node<Disruption, Disruption> enrich = Node.builder("enrich").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> {
                                enrichRuns.incrementAndGet();
                                return d;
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
                    g.edge(triage, enrich);
                    g.edge(enrich, options);
                    g.edge(options, g.end);
                });
        return GraphAgent.builder(graph).name("desk").description("Rebooks a disrupted trip").build();
    }

    private static AgentServing serving(String version, String from) {
        return AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(2)).withVersion(version, from);
    }

    /** Starts a call from a third peer, waits until the first replica has checkpointed triage and hangs, returns it. */
    private Thread callAndHang(TcpFleet.Peer first, TcpFleet.Peer caller, AtomicReference<Object> outcome)
            throws Exception {
        FleetAgents agents = FleetAgents.over(caller.group(), caller.identity().peerId()).timeout(Duration.ofSeconds(60));
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (agents.producing(Option.class).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        FleetAgent<Disruption, Option> desk = agents.agent("disruption-desk", Disruption.class, Option.class);
        Thread call = Thread.ofVirtual().start(() -> {
            try {
                outcome.set(desk.result(new Disruption("T1", "storm")).output());
            } catch (RuntimeException e) {
                outcome.set(e);
            }
        });
        assertThat(hungInOptions.await(30, TimeUnit.SECONDS)).as("the first replica reached options").isTrue();
        // The triage checkpoint reaches every replica's checkpoint space before the second replica starts.
        deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (first.checkpoints().readAll(Template.of(AgentCheckpoint.class), 10).isEmpty()
                && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(first.checkpoints().readAll(Template.of(AgentCheckpoint.class), 10)).isNotEmpty();
        return call;
    }

    @Test
    @Timeout(120)
    void aRunContinuesOnAnotherReplicaAfterItsLastCompletedStep() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer caller = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(desk("A", true, false), serving("1.0.0", null)));
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread call = callAndHang(a, caller, outcome);

        fleet.closeLater(new FleetAgentServer(b.group()).serve(desk("B", false, false), serving("1.0.0", null)));
        call.join(Duration.ofSeconds(60));
        assertThat(outcome.get()).isEqualTo(new Option("T1", "B"));
        assertThat(triageRuns).as("triage ran once: the second replica resumed after it").hasValue(1);
    }

    /**
     * SAA-Q-REL-02, a spoiler: the newest checkpoint has not reached the replica that takes the run over (the spoiler
     * withholds it). That replica resumes from the previous checkpoint, which a save keeps, and re-runs one step:
     * triage runs once, enrich twice.
     */
    @Test
    @Timeout(120)
    void aLateNewestCheckpointMeansTheNextReplicaReRunsOneStep() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer caller = fleet.peer(a.port());
        AtomicInteger enrichRuns = new AtomicInteger();
        fleet.closeLater(new FleetAgentServer(a.group()).serve(threeSteps("A", true, enrichRuns),
                serving("1.0.0", null)));
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread call = callAndHang(a, caller, outcome);
        Template<AgentCheckpoint> all = Template.of(AgentCheckpoint.class);
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (a.checkpoints().readAll(all, 10).stream().noneMatch(c -> c.seq() == 2)
                && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        // The previous checkpoint is kept beside the newest.
        assertThat(a.checkpoints().readAll(all, 10)).extracting(AgentCheckpoint::seq).contains(1L, 2L);

        // The spoiler: the newest copy is late, so the next replica does not have it, nor the head written with it
        // (a small checkpoint and its head travel together; a late bulk body alone is SAA-Q-REL-03's case).
        assertThat(a.checkpoints().take(all.where("seq", ai.badmonkey.agentspaces.api.space.Matchers.eq(2L)),
                ai.badmonkey.agentspaces.api.space.Lease.of(Duration.ofMinutes(5)), Duration.ofSeconds(5))).isPresent();
        assertThat(a.checkpoints().take(Template.of(AgentCheckpointHead.class)
                        .where("seq", ai.badmonkey.agentspaces.api.space.Matchers.eq(2L)),
                ai.badmonkey.agentspaces.api.space.Lease.of(Duration.ofMinutes(5)), Duration.ofSeconds(5))).isPresent();
        fleet.closeLater(new FleetAgentServer(b.group()).serve(threeSteps("B", false, enrichRuns),
                serving("1.0.0", null)));
        call.join(Duration.ofSeconds(60));

        assertThat(outcome.get()).isEqualTo(new Option("T1", "B"));
        assertThat(triageRuns).as("triage ran once: the previous checkpoint was there").hasValue(1);
        assertThat(enrichRuns).as("one step re-ran").hasValue(2);
    }

    @Test
    @Timeout(120)
    void aBackwardsCompatibleNewerBuildContinuesTheRunWithoutALapse() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer caller = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(desk("A", true, false), serving("1.0.0", null)));
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread call = callAndHang(a, caller, outcome);

        // 1.1.0 adds an audit step: another fingerprint, the same triage step, a version in range.
        FleetAgentServer newer = new FleetAgentServer(b.group());
        fleet.closeLater(newer.serve(desk("B", false, true), serving("1.1.0", null)));
        call.join(Duration.ofSeconds(60));
        assertThat(newer.stats().resumes()).isEqualTo(1);
        assertThat(newer.stats().resumesAcrossBuilds()).isEqualTo(1);
        assertThat(newer.stats().lapses()).isZero();
        assertThat(outcome.get()).isEqualTo(new Option("T1", "B+audited"));
        assertThat(triageRuns).hasValue(1);
        assertThat(b.checkpoints().readAll(Template.of(AgentLapse.class), 10)).isEmpty();
    }

    @Test
    @Timeout(120)
    void anIncompatibleBuildLapsesAndTheRunEndsWithAgentFailedWithoutRestarting() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer caller = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(desk("A", true, false), serving("1.0.0", null)));
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread call = callAndHang(a, caller, outcome);

        FleetAgentServer incompatible = new FleetAgentServer(b.group())
                .checkpoints(CheckpointSettings.defaults().withIncompatibleAttempts(2));
        fleet.closeLater(incompatible.serve(desk("B", false, true), serving("2.0.0", null)));
        call.join(Duration.ofSeconds(60));
        assertThat(incompatible.stats().lapses()).isEqualTo(2);
        assertThat(incompatible.stats().failedAnswers()).isEqualTo(1);
        assertThat(incompatible.stats().resumes()).isZero();
        assertThat(outcome.get()).isInstanceOf(RunException.class);
        assertThat(((Throwable) outcome.get())).rootCause().hasMessageContaining("no replica could continue")
                .hasMessageContaining("older than this build's compatible-from 2.0.0");
        assertThat(triageRuns).as("the run was never restarted from its input").hasValue(1);
    }
}
