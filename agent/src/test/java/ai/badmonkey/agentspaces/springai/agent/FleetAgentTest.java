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

import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.common.id.AgentId;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import io.spring.streamsource.Source;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.AgentEvent;
import org.springframework.ai.agent.AgentRun;
import org.springframework.ai.agent.RunEvent;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.SelectionPolicy;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.agent.tools.AgentTools;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link FleetAgent} over a {@code LocalSpace}: SAA-C-01 to C-06 and C-08 of srad/agentspaces-springai-agent.md.
 * The class and its records are public because the core's field correlation reads record components reflectively,
 * as an application's own public records allow.
 */
public class FleetAgentTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    public record Brief(String text) {
    }

    public record Plan(String steps) {
    }

    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : closing.reversed()) {
            c.close();
        }
    }

    private LocalSpace space(String name) {
        LocalSpace space = LocalSpace.builder(name, new AgentId(PeerIdentity.generate().peerId(), "caller")).build();
        closing.add(space);
        return space;
    }

    private <T extends AutoCloseable> T closed(T worker) {
        closing.add(worker);
        return worker;
    }

    private static FleetTarget target(String action, Class<?> in, Class<?> out, Space space) {
        return new FleetTarget(action, action + "co", action + "co_" + in.getSimpleName(),
                "Finds " + action + " options", in, out, space, space, Map.of());
    }

    private static Option rail(Disruption d) {
        return new Option(d.trip(), "rail for " + d.trip());
    }

    // ------------------------------------------------------------------ calls (C-01, C-02)

    @Test
    @Timeout(30)
    void aFleetAgentReturnsTheWorkersResult() throws Exception {
        LocalSpace work = space("work");
        closed(TestWorker.served(work, Disruption.class, FleetAgentTest::rail));
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(10)).agent("rail", Disruption.class, Option.class);

        assertThat(agent.getName()).isEqualTo("rail");
        assertThat(agent.getDescription()).isEqualTo("Finds rail options");
        assertThat(agent.result(new Disruption("T1", "storm")).output()).isEqualTo(new Option("T1", "rail for T1"));
    }

    @Test
    @Timeout(30)
    void withNoLiveCardTheCallFailsNamingTheActionAndItsTypes() {
        FleetAgent<Disruption, Option> agent = new FleetAgents(List::of).agent("rail", Disruption.class,
                Option.class);
        assertThat(agent.getDescription()).contains("rail", "Disruption", "Option");
        assertThatThrownBy(() -> agent.result(new Disruption("T1", "storm")))
                .isInstanceOf(RunException.class)
                .hasRootCauseInstanceOf(FleetCallException.class)
                .rootCause().hasMessageContaining("'rail'").hasMessageContaining(Disruption.class.getName())
                .hasMessageContaining(Option.class.getName());
    }

    @Test
    @Timeout(30)
    void resolutionIsLiveSoANewCardIsCallableWithoutRebuildingTheAgent() throws Exception {
        LocalSpace work = space("work");
        List<FleetTarget> cards = new CopyOnWriteArrayList<>();
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.copyOf(cards))
                .timeout(Duration.ofSeconds(10)).agent("rail", Disruption.class, Option.class);
        assertThatThrownBy(() -> agent.result(new Disruption("T1", "storm"))).isInstanceOf(RunException.class);

        cards.add(target("rail", Disruption.class, Option.class, work));
        closed(TestWorker.served(work, Disruption.class, FleetAgentTest::rail));
        assertThat(agent.result(new Disruption("T2", "strike")).output().carrier()).isEqualTo("rail for T2");
    }

    @Test
    @Timeout(30)
    void anAddressedActionsInputCarriesItsAddressTag() throws Exception {
        LocalSpace work = space("work");
        // An implied take claims only entries addressed to it (SPEC §10.6, the embabel-action kind).
        closed(TestWorker.addressed(work, Disruption.class, "railco.rail", FleetAgentTest::rail));
        FleetTarget addressed = new FleetTarget("rail", "railco", "railco_Disruption", "Finds rail options",
                Disruption.class, Option.class, work, work, Map.of("aspace.action", "railco.rail"));
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(addressed))
                .timeout(Duration.ofSeconds(10)).agent("rail", Disruption.class, Option.class);
        assertThat(agent.result(new Disruption("T3", "storm")).output().carrier()).isEqualTo("rail for T3");
    }

    /**
     * srad/springai-callback-updates.md §10.12: a worker whose result the rule gate refused answers {@code Refused}
     * under the call's reply tag; the call fails at once with {@link FleetRefusedException}, and as a model's tool
     * {@link FleetRefusalFeature} hands the model the refusal as the tool's result.
     */
    @Test
    @Timeout(30)
    void aRefusedAnswerFailsTheCallAtOnceAndReachesAModelAsTheToolResult() throws Exception {
        LocalSpace work = space("work");
        Thread refuser = Thread.ofVirtual().start(() -> {
            var taken = work.take(ai.badmonkey.agentspaces.api.space.Template.of(Disruption.class),
                    ai.badmonkey.agentspaces.api.space.Lease.of(Duration.ofSeconds(30)), Duration.ofSeconds(20));
            taken.ifPresent(t -> work.complete(t, new ai.badmonkey.agentspaces.agent.remote.Refused(1, "r1", "T1",
                    "approval-mismatch", "the approval was for another entry"),
                    ai.badmonkey.agentspaces.api.space.Lease.of(Duration.ofMinutes(1)),
                    Map.of(FleetAgent.REPLY_TAG, t.tags().get(FleetAgent.REPLY_TAG))));
        });
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(20)).agent("rail", Disruption.class, Option.class);
        long started = System.nanoTime();
        assertThatThrownBy(() -> agent.result(new Disruption("T1", "storm")))
                .rootCause().isInstanceOf(FleetRefusedException.class).hasMessageContaining("approval-mismatch");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("not the 20 s timeout").isLessThan(Duration.ofSeconds(10));
        refuser.join();

        FleetRefusedException refused = new FleetRefusedException("rail", "e-1", new ai.badmonkey.agentspaces.agent.remote.Refused(
                1, "r1", "T1", "approval-mismatch", "the approval was for another entry"));
        String toolResult = new FleetRefusalFeature().aroundToolCall((name, arguments, context) -> {
            throw new IllegalStateException("tool failed", refused);
        }, "rail", "{}", null);
        assertThat(toolResult).contains("\"refused\":true").contains("\"kind\":\"approval-mismatch\"");
    }

    // ------------------------------------------------------------------ correlation (C-06)

    @Test
    @Timeout(60)
    void concurrentCallersOfRecordsThatShareNoFieldsEachGetTheirOwnAnswer() throws Exception {
        LocalSpace work = space("work");
        closed(TestWorker.served(work, Brief.class, b -> new Plan("plan for " + b.text())));
        FleetAgent<Brief, Plan> agent = new FleetAgents(() -> List.of(target("planner", Brief.class, Plan.class,
                work))).timeout(Duration.ofSeconds(20)).agent("planner", Brief.class, Plan.class);

        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Plan>> plans = IntStream.range(0, 8)
                    .mapToObj(i -> callers.submit(() -> agent.result(new Brief("brief-" + i)).output())).toList();
            for (int i = 0; i < plans.size(); i++) {
                assertThat(plans.get(i).get(30, TimeUnit.SECONDS).steps()).isEqualTo("plan for brief-" + i);
            }
        }
    }

    @Test
    @Timeout(60)
    void aWorkerThatCopiesNoTagsIsMatchedBySharedFields() throws Exception {
        LocalSpace work = space("work");
        closed(TestWorker.plain(work, Disruption.class, FleetAgentTest::rail));
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(20)).agent("rail", Disruption.class, Option.class);

        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Option>> options = IntStream.range(0, 4)
                    .mapToObj(i -> callers.submit(() -> agent.result(new Disruption("T" + i, "storm")).output()))
                    .toList();
            for (int i = 0; i < options.size(); i++) {
                assertThat(options.get(i).get(30, TimeUnit.SECONDS).trip()).isEqualTo("T" + i);
            }
        }
    }

    @Test
    @Timeout(30)
    void aResultTaggedForAnotherCallIsNeverTaken() throws Exception {
        LocalSpace work = space("work");
        // A worker that answers someone else first, with the same trip, then this call.
        Thread worker = Thread.ofVirtual().start(() -> {
            TakenEntry<Disruption> taken = work.take(Template.of(Disruption.class), Lease.of(Duration.ofMinutes(1)),
                    Duration.ofSeconds(10)).orElseThrow();
            Disruption d = taken.entry();
            work.write(new Option(d.trip(), "decoy"), Lease.of(Duration.ofMinutes(1)),
                    Map.of(FleetAgent.REPLY_TAG, "someone-else"));
            work.write(new Option(d.trip(), "mine"), Lease.of(Duration.ofMinutes(1)),
                    Map.of(FleetAgent.REPLY_TAG, taken.tags().get(FleetAgent.REPLY_TAG)));
            work.complete(taken);
        });
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(10)).agent("rail", Disruption.class, Option.class);
        assertThat(agent.result(new Disruption("T5", "storm")).output().carrier()).isEqualTo("mine");
        worker.join();
    }

    // ------------------------------------------------------------------ timeout, crash, cancel (C-03, C-04)

    @Test
    @Timeout(30)
    void aTimeoutTakesBackTheUnclaimedInputAndNamesTheEntry() {
        LocalSpace work = space("work");
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofMillis(300)).agent("rail", Disruption.class, Option.class);

        assertThatThrownBy(() -> agent.result(new Disruption("T6", "storm")))
                .isInstanceOf(RunException.class)
                .rootCause().isInstanceOf(FleetCallException.class)
                .hasMessageContaining("within PT0.3S").hasMessageContaining("railco").hasMessageContaining("entry");
        assertThat(work.readAll(Template.of(Disruption.class), 10)).isEmpty();
    }

    @Test
    @Timeout(30)
    void aTimeoutLeavesAClaimedInputToItsWorker() throws Exception {
        LocalSpace work = space("work");
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofMillis(500)).agent("rail", Disruption.class, Option.class);
        Thread caller = Thread.ofVirtual().start(() ->
                assertThatThrownBy(() -> agent.result(new Disruption("T7", "storm"))).isInstanceOf(RunException.class));
        TakenEntry<Disruption> held = work.take(Template.of(Disruption.class), Lease.of(Duration.ofMinutes(1)),
                Duration.ofSeconds(10)).orElseThrow();
        caller.join();
        // Not withdrawn: the worker still holds it and completes it late.
        work.complete(held, new Option("T7", "late"), Lease.of(Duration.ofMinutes(1)));
        assertThat(work.readAll(Template.of(Option.class), 10)).extracting(Option::carrier).containsExactly("late");
    }

    @Test
    @Timeout(60)
    void aCrashedWorkersInputIsOfferedAgainAndAnsweredWithNoCallerAction() throws Exception {
        LocalSpace work = space("work");
        closed(TestWorker.crashing(work, Disruption.class, Duration.ofMillis(400)));
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(30)).agent("rail", Disruption.class, Option.class);

        List<FleetCallEvent.Kind> kinds = new ArrayList<>();
        Object output = null;
        try (AgentRun<Option> run = agent.run(new Disruption("T8", "storm"))) {
            Source<AgentEvent> events = run.events(); // a run has one consumer: the output arrives as its last event
            while (events.receiveNext()) {
                AgentEvent next = events.next();
                if (next instanceof FleetCallEvent event) {
                    kinds.add(event.kind());
                    if (event.kind() == FleetCallEvent.Kind.REOFFERED) {
                        // A second replica comes up only once the first one's lease has lapsed.
                        closed(TestWorker.served(work, Disruption.class, FleetAgentTest::rail));
                    }
                } else if (next instanceof RunEvent.RunCompletedEvent completed) {
                    output = completed.output();
                }
            }
        }
        assertThat(output).isEqualTo(new Option("T8", "rail for T8"));
        assertThat(kinds).containsSubsequence(FleetCallEvent.Kind.WRITTEN, FleetCallEvent.Kind.CLAIMED,
                FleetCallEvent.Kind.REOFFERED, FleetCallEvent.Kind.COMPLETED);
    }

    @Test
    @Timeout(30)
    void cancellingTheRunTakesBackTheUnclaimedInput() throws Exception {
        LocalSpace work = space("work");
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(30)).agent("rail", Disruption.class, Option.class);
        List<AgentEvent> seen = new ArrayList<>();
        try (AgentRun<Option> run = agent.run(new Disruption("T9", "storm"))) {
            Source<AgentEvent> events = run.events();
            // A cancelled run ends its stream with the cancellation, and with no RunFailedEvent before it.
            assertThatThrownBy(() -> {
                while (events.receiveNext()) {
                    AgentEvent next = events.next();
                    seen.add(next);
                    if (next instanceof FleetCallEvent event && event.kind() == FleetCallEvent.Kind.WRITTEN) {
                        run.cancel();
                    }
                }
            }).hasRootCauseInstanceOf(InterruptedException.class);
        }
        assertThat(seen).noneMatch(e -> e instanceof RunEvent.RunFailedEvent);
        awaitEmpty(work, Disruption.class);
    }

    // ------------------------------------------------------------------ in graphs and as a tool (C-05)

    @Test
    @Timeout(30)
    void aFleetAgentIsASubAgentNodeOfAGraph() throws Exception {
        LocalSpace work = space("work");
        closed(TestWorker.served(work, Disruption.class, FleetAgentTest::rail));
        FleetAgent<Disruption, Option> rail = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(10)).agent("rail", Disruption.class, Option.class);
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> node = AgentNodes.subAgent("rail", rail);
                    g.edge(g.start, node);
                    g.edge(node, g.end);
                });
        assertThat(GraphAgent.builder(graph).build().result(new Disruption("T10", "storm")).output())
                .isEqualTo(new Option("T10", "rail for T10"));
    }

    @Test
    @Timeout(30)
    void aLosingParallelBranchTakesBackItsUnclaimedInput() throws Exception {
        LocalSpace railSpace = space("rail");
        LocalSpace airSpace = space("air");
        closed(TestWorker.served(railSpace, Disruption.class, FleetAgentTest::rail));
        FleetAgents fleet = new FleetAgents(() -> List.of(target("rail", Disruption.class, Option.class, railSpace),
                target("air", Disruption.class, Option.class, airSpace))).timeout(Duration.ofSeconds(20));
        FleetAgent<Disruption, Option> rail = fleet.agent("rail", Disruption.class, Option.class);
        FleetAgent<Disruption, Option> air = fleet.agent("air", Disruption.class, Option.class); // nobody answers
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> options = AgentNodes.parallel("options",
                            List.of(AgentNodes.subAgent("rail", rail), AgentNodes.subAgent("air", air)),
                            SelectionPolicy.<Option>first(),
                            os -> os.stream().filter(Objects::nonNull).findFirst().orElseThrow(), Option.class);
                    g.edge(g.start, options);
                    g.edge(options, g.end);
                });
        assertThat(GraphAgent.builder(graph).build().result(new Disruption("T11", "storm")).output().carrier())
                .isEqualTo("rail for T11");
        awaitEmpty(airSpace, Disruption.class);
    }

    @Test
    @Timeout(30)
    void aFleetAgentIsATool() throws Exception {
        LocalSpace work = space("work");
        closed(TestWorker.served(work, Disruption.class, FleetAgentTest::rail));
        FleetAgent<Disruption, Option> rail = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(10)).agent("rail", Disruption.class, Option.class);
        var tool = AgentTools.asToolCallback(rail);
        assertThat(tool.getToolDefinition().name()).isEqualTo("rail");
        assertThat(tool.getToolDefinition().description()).isEqualTo("Finds rail options");
        assertThat(tool.call("{\"trip\":\"T12\",\"cause\":\"storm\"}")).contains("rail for T12");
    }

    // ------------------------------------------------------------------ events (C-08)

    @Test
    @Timeout(30)
    void aCallReportsItsStagesInTheRunsEventStream() throws Exception {
        LocalSpace work = space("work");
        closed(TestWorker.served(work, Disruption.class, FleetAgentTest::rail));
        FleetAgent<Disruption, Option> agent = new FleetAgents(() -> List.of(target("rail", Disruption.class,
                Option.class, work))).timeout(Duration.ofSeconds(10)).agent("rail", Disruption.class, Option.class);
        List<FleetCallEvent> seen = new ArrayList<>();
        Object output = null;
        try (AgentRun<Option> run = agent.run(new Disruption("T13", "storm"))) {
            Source<AgentEvent> events = run.events();
            while (events.receiveNext()) {
                AgentEvent next = events.next();
                if (next instanceof FleetCallEvent event) {
                    seen.add(event);
                } else if (next instanceof RunEvent.RunCompletedEvent completed) {
                    output = completed.output();
                }
            }
        }
        assertThat(output).isEqualTo(new Option("T13", "rail for T13"));
        assertThat(seen).extracting(FleetCallEvent::kind)
                .startsWith(FleetCallEvent.Kind.WRITTEN).endsWith(FleetCallEvent.Kind.COMPLETED);
        assertThat(seen).allSatisfy(e -> {
            assertThat(e.action()).isEqualTo("rail");
            assertThat(e.agent()).isEqualTo("railco");
            assertThat(e.entryId()).isNotBlank();
        });
    }

    private static void awaitEmpty(Space space, Class<?> type) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!space.readAll(Template.of(type), 10).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(space.readAll(Template.of(type), 10)).as("inputs left in " + type.getSimpleName()).isEmpty();
    }

    @SuppressWarnings("unused")
    private static <T> Optional<T> none() {
        return Optional.empty();
    }
}
