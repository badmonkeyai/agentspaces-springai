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
import ai.badmonkey.agentspaces.api.ad.CardAction;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Served agents (srad/agentspaces-springai-agent.md SAA-S-01 to S-09) over a {@code LocalSpace}, called by fleet agents. */
public class FleetAgentServerTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    public record Brief(String text) {
    }

    public record Plan(String steps) {
    }

    private final PeerIdentity identity = PeerIdentity.generate();
    private final LocalSpace desk = LocalSpace.builder("desk", identity.agent("host")).build();
    private final LocalSpace lane = LocalSpace.builder("lane", identity.agent("host")).build();
    private final LocalSpace checkpoints = LocalSpace.builder("checkpoints", identity.agent("host")).build();
    private final AgentSpaces spaces = new AgentSpaces(identity, InstantSource.system());
    private final AgentSpaces.GroupContext group = spaces.register("g", GroupId.of("zServe"), null, null)
            .space("desk", desk).space("lane", lane).space("checkpoints", checkpoints);
    private final FleetAgentServer server = new FleetAgentServer(group);
    private final List<AgentBinder.Bound> bound = new ArrayList<>();

    @AfterEach
    void tearDown() {
        bound.forEach(AgentBinder.Bound::close);
        spaces.close();
        desk.close();
        lane.close();
        checkpoints.close();
    }

    /** A one-node graph agent, the node seeing its execution context. */
    private static <I, O> Agent<I, O> agent(String node, Class<I> in, Class<O> out,
                                            BiFunction<I, ExecutionContext, O> work) {
        Graph<I, O> graph = Graph.builder().inputType(in).outputType(out).build(g -> {
            Node<I, O> step = Node.builder(node).inputType(in).outputType(out).action(ExecutionContext.class, work).build();
            g.edge(g.start, step);
            g.edge(step, g.end);
        });
        return GraphAgent.builder(graph).name(node).description("Finds " + node + " options").build();
    }

    private static Option rail(Disruption d, ExecutionContext context) {
        return new Option(d.trip(), "rail for " + d.trip());
    }

    private AgentBinder.Bound serve(Agent<?, ?> agent, AgentServing serving) {
        AgentBinder.Bound b = server.serve(agent, serving);
        bound.add(b);
        return b;
    }

    /** A fleet agent addressed to a serving, as {@link FleetTarget#of} builds it from the served card. */
    private <I, O> FleetAgent<I, O> caller(String serving, Class<I> in, Class<O> out, Duration timeout) {
        FleetTarget target = new FleetTarget(serving, serving, serving + "_" + in.getSimpleName(), "", in, out, desk,
                desk, Map.of("aspace.action", serving + "." + serving));
        return new FleetAgents(() -> List.of(target)).timeout(timeout).agent(serving, in, out);
    }

    /**
     * SAA-Q-PERF-03: a replica with no run in flight writes nothing on a cadence. After one run and its clean-up, the
     * serving's space and the checkpoint space do not change for three take leases: no renewals, no checkpoint
     * refreshes, no sweeps that write.
     */
    @Test
    @Timeout(60)
    void anIdleServingWritesNothing() throws Exception {
        serve(agent("rail", Disruption.class, Option.class, FleetAgentServerTest::rail),
                AgentServing.of("rail", Disruption.class, Option.class).withSpace("desk")
                        .withLease(Duration.ofSeconds(1)));
        assertThat(caller("rail", Disruption.class, Option.class, Duration.ofSeconds(20))
                .result(new Disruption("T1", "storm")).output()).isEqualTo(new Option("T1", "rail for T1"));
        assertThat(desk.changeSignals()).as("the space keeps a change counter").isNotEqualTo(-1);

        // Let the run's own clean-up (result, superseded checkpoints) settle: quiet for one second.
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        long seenDesk;
        long seenCheckpoints;
        do {
            seenDesk = desk.changeSignals();
            seenCheckpoints = checkpoints.changeSignals();
            Thread.sleep(1_000);
        } while ((desk.changeSignals() != seenDesk || checkpoints.changeSignals() != seenCheckpoints)
                && System.nanoTime() < deadline);

        desk.awaitChange(seenDesk, Duration.ofSeconds(3)); // three leases of 1 s
        assertThat(desk.changeSignals()).as("no write to the serving's space while idle").isEqualTo(seenDesk);
        assertThat(checkpoints.changeSignals()).as("no write to the checkpoint space while idle")
                .isEqualTo(seenCheckpoints);
    }

    @Test
    @Timeout(30)
    void aServedAgentIsAFunctionOnItsOwnCardAndAnswersAFleetAgent() throws Exception {
        AgentBinder.Bound b = serve(agent("rail", Disruption.class, Option.class, FleetAgentServerTest::rail),
                AgentServing.of("disruption-desk", Disruption.class, Option.class).withSpace("desk")
                        .withVersion("1.4.0", null));

        assertThat(b.agentId().localName()).isEqualTo("disruption-desk");
        CardAction action = b.card().actions().get(0);
        assertThat(action.name()).isEqualTo("disruption-desk");
        assertThat(action.kind()).isEqualTo(CardAction.EMBABEL_ACTION);
        assertThat(action.space()).isEqualTo("desk");
        assertThat(action.description()).isEqualTo("Finds rail options"); // the agent's own, when the serving has none
        assertThat(b.card().costHints()).containsEntry("framework", "spring-ai-agent")
                .containsEntry("agent.version", "1.4.0").containsEntry("agent.compatible-from", "1.0.0")
                .containsKey("saa.version");

        assertThat(caller("disruption-desk", Disruption.class, Option.class, Duration.ofSeconds(10))
                .result(new Disruption("T1", "storm")).output()).isEqualTo(new Option("T1", "rail for T1"));
    }

    @Test
    @Timeout(60)
    void concurrentCallersOfRecordsThatShareNoFieldsEachGetTheirOwnAnswer() throws Exception {
        serve(agent("planner", Brief.class, Plan.class, (b, c) -> new Plan("plan for " + b.text())),
                AgentServing.of("planner", Brief.class, Plan.class).withSpace("desk").withConcurrency(3));
        FleetAgent<Brief, Plan> planner = caller("planner", Brief.class, Plan.class, Duration.ofSeconds(20));
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Plan>> plans = IntStream.range(0, 6)
                    .mapToObj(i -> callers.submit(() -> planner.result(new Brief("brief-" + i)).output())).toList();
            for (int i = 0; i < plans.size(); i++) {
                assertThat(plans.get(i).get(30, TimeUnit.SECONDS).steps()).isEqualTo("plan for brief-" + i);
            }
        }
    }

    @Test
    @Timeout(30)
    void theRunIdDerivesFromTheEntryAndTheSessionFromItsTag() throws Exception {
        AtomicReference<String> runId = new AtomicReference<>();
        AtomicReference<String> sessionId = new AtomicReference<>();
        serve(agent("rail", Disruption.class, Option.class, (d, c) -> {
            runId.set(c.getRunId().runId());
            sessionId.set(c.getRunId().sessionId());
            return rail(d, c);
        }), AgentServing.of("desk-fn", Disruption.class, Option.class).withSpace("desk"));

        var written = desk.write(new Disruption("T2", "storm"), Lease.of(Duration.ofMinutes(1)),
                Map.of("aspace.action", "desk-fn.desk-fn", "aspace.session", "trip-T2", FleetAgent.REPLY_TAG, "r-2"));
        List<Space.Entry<Option>> results = await(() -> desk.readAllEntries(Template.of(Option.class), 10));
        assertThat(results).singleElement().satisfies(e -> assertThat(e.tags())
                .containsEntry(FleetAgent.REPLY_TAG, "r-2").containsEntry("aspace.session", "trip-T2"));
        assertThat(runId.get()).isEqualTo("desk-fn:" + written.entryId());
        assertThat(sessionId.get()).isEqualTo("trip-T2");
    }

    @Test
    @Timeout(30)
    void theSessionTagIsPreservedOnRunIdentificationEvenWhenSessionIsNone() throws Exception {
        AtomicReference<String> sessionId = new AtomicReference<>();
        AgentServing serving = new AgentServing("desk-no-session", "", Disruption.class, Option.class, "desk",
                Duration.ofMinutes(1), 1, "none", 3, "1.0.0", null, false);
        serve(agent("rail", Disruption.class, Option.class, (d, c) -> {
            sessionId.set(c.getRunId().sessionId());
            return rail(d, c);
        }), serving);

        desk.write(new Disruption("T2b", "storm"), Lease.of(Duration.ofMinutes(1)),
                Map.of("aspace.action", "desk-no-session.desk-no-session", "aspace.session", "case-T2b",
                        FleetAgent.REPLY_TAG, "r-2b"));
        await(() -> desk.readAllEntries(Template.of(Option.class), 10));
        assertThat(sessionId.get()).isEqualTo("case-T2b");
    }

    @Test
    @Timeout(60)
    void theLeaseIsRenewedWhileTheRunMakesProgress() throws Exception {
        // Three nodes of 1.5 s under a 2 s lease: the run outlasts its lease unless each node renews it, and a lapsed
        // entry would be taken again by the serving's second loop.
        AtomicInteger firstSteps = new AtomicInteger();
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> a = Node.builder("a").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> { firstSteps.incrementAndGet(); return pause(d); })
                            .build();
                    Node<Disruption, Disruption> b = Node.builder("b").inputType(Disruption.class)
                            .outputType(Disruption.class).action(FleetAgentServerTest::pause).build();
                    Node<Disruption, Option> c = Node.builder("c").inputType(Disruption.class).outputType(Option.class)
                            .action(d -> rail(pause(d), null)).build();
                    g.edge(g.start, a);
                    g.edge(a, b);
                    g.edge(b, c);
                    g.edge(c, g.end);
                });
        serve(GraphAgent.builder(graph).name("slow").description("slow").build(),
                AgentServing.of("slow", Disruption.class, Option.class).withSpace("desk")
                        .withLease(Duration.ofSeconds(2)).withConcurrency(2)); // a lapse would be re-taken by the second loop
        assertThat(caller("slow", Disruption.class, Option.class, Duration.ofSeconds(30))
                .result(new Disruption("T3", "storm")).output().carrier()).isEqualTo("rail for T3");
        assertThat(firstSteps).as("the run was never re-taken after a lapsed lease").hasValue(1);
    }

    @Test
    @Timeout(30)
    void anOutputOfTheWrongTypeAnswersAgentFailedAndTheCallerFailsAtOnce() {
        // The agent produces a Plan; the serving promises an Option.
        serve(agent("confused", Disruption.class, Plan.class, (d, c) -> new Plan("not an option")),
                AgentServing.of("confused", Disruption.class, Option.class).withSpace("desk"));
        long start = System.nanoTime();
        assertThatThrownBy(() -> caller("confused", Disruption.class, Option.class, Duration.ofSeconds(20))
                .result(new Disruption("T4", "storm")))
                .isInstanceOf(RunException.class).rootCause().isInstanceOf(FleetCallException.class)
                .hasMessageContaining(Plan.class.getName()).hasMessageContaining(Option.class.getName());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(desk.readAll(Template.of(Option.class), 10)).isEmpty();
    }

    @Test
    @Timeout(60)
    void aFailingRunIsRetriedThenAnswersAgentFailedAfterMaxAttempts() {
        AtomicInteger attempts = new AtomicInteger();
        serve(agent("broken", Disruption.class, Option.class, (d, c) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("the model is down");
        }), AgentServing.of("broken", Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(1)).withMaxAttempts(2));
        assertThatThrownBy(() -> caller("broken", Disruption.class, Option.class, Duration.ofSeconds(30))
                .result(new Disruption("T5", "storm")))
                .isInstanceOf(RunException.class).rootCause()
                .hasMessageContaining("failed 2 time(s)").hasMessageContaining("the model is down");
        assertThat(attempts).hasValue(2);
    }

    @Test
    @Timeout(60)
    void aRunThatFailsOnceIsAnsweredOnItsRetry() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        serve(agent("flaky", Disruption.class, Option.class, (d, c) -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("transient");
            }
            return rail(d, c);
        }), AgentServing.of("flaky", Disruption.class, Option.class).withSpace("desk").withLease(Duration.ofSeconds(1)));
        assertThat(caller("flaky", Disruption.class, Option.class, Duration.ofSeconds(30))
                .result(new Disruption("T6", "storm")).output().carrier()).isEqualTo("rail for T6");
        assertThat(attempts).hasValue(2);
    }

    @Test
    @Timeout(30)
    void aFlowPlacesAServedAgentAsAStageBesideItsFunctionBinding() throws Exception {
        Agent<Disruption, Option> rail = agent("rail", Disruption.class, Option.class, FleetAgentServerTest::rail);
        AgentServing serving = AgentServing.of("rail-desk", Disruption.class, Option.class).withSpace("desk");
        serve(rail, serving);
        // As FlowReconciler does with a catalogue entry: bind(bindable, instance, overrides, record tags).
        AgentBinder.Bound stage = group.binder().bind(server.takesFor(rail, serving), "rail-stage",
                Map.of("space", "lane"), Map.of("flow", "rebooking", "flowVersion", "2"));
        bound.add(stage);
        assertThat(stage.card().actions().get(0).kind()).isEqualTo(CardAction.TAKE);

        lane.write(new Disruption("T7", "storm"), Lease.of(Duration.ofMinutes(1))); // the previous stage's result
        List<Space.Entry<Option>> results = await(() -> lane.readAllEntries(Template.of(Option.class), 10));
        assertThat(results).singleElement().satisfies(e -> {
            assertThat(e.value()).isEqualTo(new Option("T7", "rail for T7"));
            assertThat(e.tags()).containsEntry("flow", "rebooking");
        });
        // The function binding still answers addressed calls.
        assertThat(caller("rail-desk", Disruption.class, Option.class, Duration.ofSeconds(10))
                .result(new Disruption("T8", "storm")).output().carrier()).isEqualTo("rail for T8");
    }

    private static Disruption pause(Disruption d) {
        try {
            Thread.sleep(1_500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return d;
    }

    private static <T> List<T> await(Supplier<List<T>> read) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        List<T> seen = read.get();
        while (seen.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(25);
            seen = read.get();
        }
        return seen;
    }
}
