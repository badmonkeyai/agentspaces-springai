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
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.measure.Direction;
import ai.badmonkey.agentspaces.measure.Measure;
import ai.badmonkey.agentspaces.measure.Rec;
import ai.badmonkey.agentspaces.measure.Unit;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SAA-Q-PERF-04 (srad/agentspaces-springai-agent.md §10.15): a fleet call adds at most one write and one take to
 * Spring AI Agent's own cost on each node, measured against the same agent called in process. The caller and the
 * served agent share one {@code LocalSpace} through two counting views, so each side's space operations are counted
 * on their own; checkpoints are off, since a checkpoint is SAA's own cost, in process or not. The operation counts are
 * deterministic and asserted; the latencies of both paths are recorded as measurements (owner rule 2026-11-15), not
 * judged here.
 */
public class FleetAgentOverheadTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    private static final int CALLS = 40;
    private static final int WARM_UP = 5;

    /** The space operations one side made. */
    static final class Ops {
        final AtomicLong writes = new AtomicLong();
        final AtomicLong takes = new AtomicLong();
        /** Completions that wrote a result entry: a write. */
        final AtomicLong resultWrites = new AtomicLong();
        /** Completions without a result: they remove the taken entry and write nothing. */
        final AtomicLong completions = new AtomicLong();

        long allWrites() {
            return writes.get() + resultWrites.get();
        }

        void reset() {
            writes.set(0);
            takes.set(0);
            resultWrites.set(0);
            completions.set(0);
        }

        /** A view of {@code space} that counts this side's writes and takes. */
        Space view(Space space) {
            return (Space) Proxy.newProxyInstance(Space.class.getClassLoader(), new Class<?>[]{Space.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "write" -> writes.incrementAndGet();
                            case "take" -> takes.incrementAndGet();
                            case "complete" -> (args.length >= 2 ? resultWrites : completions).incrementAndGet();
                            default -> {
                            }
                        }
                        try {
                            return method.invoke(space, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    private final PeerIdentity identity = PeerIdentity.generate();
    private final LocalSpace desk = LocalSpace.builder("desk", identity.agent("host")).build();
    private final Ops served = new Ops();
    private final Ops calling = new Ops();
    private final AgentSpaces spaces = new AgentSpaces(identity, InstantSource.system());
    private final AgentSpaces.GroupContext group = spaces.register("g", GroupId.of("zOverhead"), null, null)
            .space("desk", served.view(desk));
    private AgentBinder.Bound bound;

    @AfterEach
    void tearDown() {
        if (bound != null) {
            bound.close();
        }
        spaces.close();
        desk.close();
    }

    private static Agent<Disruption, Option> rail() {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> step = Node.builder("rail").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> new Option(d.trip(), "rail for " + d.trip()))
                            .build();
                    g.edge(g.start, step);
                    g.edge(step, g.end);
                });
        return GraphAgent.builder(graph).name("rail").description("Finds rail options").build();
    }

    @Test
    @Timeout(120)
    void aFleetCallAddsAtMostOneWriteAndOneTakePerNode() {
        Agent<Disruption, Option> inProcess = rail();
        bound = new FleetAgentServer(group).serve(rail(), AgentServing.of("rail", Disruption.class, Option.class)
                .withSpace("desk").withCheckpoint(false).withLease(Duration.ofSeconds(30)));
        Space callerDesk = calling.view(desk);
        FleetTarget target = new FleetTarget("rail", "rail", "rail_Disruption", "", Disruption.class, Option.class,
                callerDesk, callerDesk, Map.of("aspace.action", "rail.rail"));
        FleetAgent<Disruption, Option> overFleet = new FleetAgents(() -> List.of(target))
                .timeout(Duration.ofSeconds(20)).agent("rail", Disruption.class, Option.class);

        for (int i = 0; i < WARM_UP; i++) {
            assertThat(overFleet.result(new Disruption("W" + i, "storm")).output().carrier()).startsWith("rail");
            inProcess.result(new Disruption("W" + i, "storm"));
        }
        served.reset();
        calling.reset();

        double[] fleetMs = new double[CALLS];
        double[] localMs = new double[CALLS];
        for (int i = 0; i < CALLS; i++) {
            Disruption input = new Disruption("T" + i, "storm");
            long start = System.nanoTime();
            assertThat(overFleet.result(input).output()).isEqualTo(new Option("T" + i, "rail for T" + i));
            fleetMs[i] = (System.nanoTime() - start) / 1e6;
            start = System.nanoTime();
            assertThat(inProcess.result(input).output()).isEqualTo(new Option("T" + i, "rail for T" + i));
            localMs[i] = (System.nanoTime() - start) / 1e6;
        }

        // The caller: one write (the input) and at most one take (the result) per call.
        assertThat(calling.allWrites()).as("caller writes").isLessThanOrEqualTo(CALLS);
        assertThat(calling.takes.get()).as("caller takes").isLessThanOrEqualTo(CALLS);
        // The served agent: one take (the input) and one write (the completion with its result) per call.
        assertThat(served.takes.get()).as("served takes").isLessThanOrEqualTo(CALLS);
        assertThat(served.allWrites()).as("served writes").isLessThanOrEqualTo(CALLS);

        Rec seeded = Rec.with().seed(CALLS);
        Measure.record("springai-agent.fleet-call.caller-writes-per-call", Unit.COUNT, Direction.LOWER,
                (double) calling.allWrites() / CALLS, seeded);
        Measure.record("springai-agent.fleet-call.caller-takes-per-call", Unit.COUNT, Direction.LOWER,
                (double) calling.takes.get() / CALLS, seeded);
        Measure.record("springai-agent.fleet-call.served-writes-per-call", Unit.COUNT, Direction.LOWER,
                (double) served.allWrites() / CALLS, seeded);
        Measure.record("springai-agent.fleet-call.served-takes-per-call", Unit.COUNT, Direction.LOWER,
                (double) served.takes.get() / CALLS, seeded);
        Measure.samples("springai-agent.fleet-call.latency", Unit.MS, Direction.LOWER, fleetMs, Rec.with());
        Measure.samples("springai-agent.in-process-call.latency", Unit.MS, Direction.LOWER, localMs, Rec.with());
    }
}
