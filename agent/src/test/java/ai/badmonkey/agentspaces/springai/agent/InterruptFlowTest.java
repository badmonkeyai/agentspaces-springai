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

import ai.badmonkey.agentspaces.api.ad.AssetCard;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.connect.AssetInvocations;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocation;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocationResult;
import ai.badmonkey.agentspaces.identity.AdvertisementSigner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.InteractionRequiredException;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.checkpoint.CheckpointFeature;
import org.springframework.ai.agent.checkpoint.InMemoryCheckpointStore;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Interrupts on served agents over TCP (srad/agentspaces-springai-agent.md §3.5, SAA-H-01 to H-04, H-06, SAA-C-07,
 * SAA-Q-SEC-02): a run that stops for an answer answers its take with {@link AgentInterrupted}; an answer from the
 * caller, or a decision from the desk's issuer, resumes it on any replica serving the agent; a decision from anyone
 * else is ignored; and a fleet call inside another agent's run interrupts that run in turn.
 */
public class InterruptFlowTest {

    public record Disruption(String trip, String cause) {
    }

    public record Option(String trip, String carrier) {
    }

    private static final String SERVING = "disruption-desk";

    private final TcpFleet fleet = new TcpFleet();

    @AfterEach
    void tearDown() throws Exception {
        fleet.close();
    }

    /** triage, then an interrupt asking which carrier (a value the answerer supplies), then confirm. */
    static Agent<Disruption, Option> askingForACarrier(String replica) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> triage = Node.builder("triage").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> d).build();
                    Node<Disruption, Option> carrier = AgentNodes.interrupt("carrier", Disruption.class,
                            Option.class, d -> "Which carrier for " + d.trip() + "?");
                    Node<Option, Option> confirm = Node.builder("confirm").inputType(Option.class)
                            .outputType(Option.class)
                            .action(o -> new Option(o.trip(), o.carrier() + " confirmed by " + replica)).build();
                    g.edge(g.start, triage);
                    g.edge(triage, carrier);
                    g.edge(carrier, confirm);
                    g.edge(confirm, g.end);
                });
        return GraphAgent.builder(graph).name("desk").build();
    }

    /** propose, then an interrupt that shows the proposal for approval (its own type), then book. */
    static Agent<Disruption, Option> approvingAProposal() {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> propose = Node.builder("propose").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> new Option(d.trip(), "partner")).build();
                    Node<Option, Option> approve = AgentNodes.interrupt("approve", Option.class, Option.class,
                            o -> o);
                    Node<Option, Option> book = Node.builder("book").inputType(Option.class).outputType(Option.class)
                            .action(o -> new Option(o.trip(), o.carrier() + " booked")).build();
                    g.edge(g.start, propose);
                    g.edge(propose, approve);
                    g.edge(approve, book);
                    g.edge(book, g.end);
                });
        return GraphAgent.builder(graph).name("desk").build();
    }

    /** triage, then a yes-or-no interrupt, then the carrier by the answer. */
    private static Agent<Disruption, Option> askingYesOrNo() {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> triage = Node.builder("triage").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> d).build();
                    Node<Disruption, Boolean> overFare = AgentNodes.interrupt("over-fare", Disruption.class,
                            Boolean.class, d -> "Rebook " + d.trip() + " at 340 EUR over fare?");
                    Node<Boolean, Option> pick = Node.builder("pick").inputType(Boolean.class)
                            .outputType(Option.class).action(yes -> new Option("T1", yes ? "partner" : "own"))
                            .build();
                    g.edge(g.start, triage);
                    g.edge(triage, overFare);
                    g.edge(overFare, pick);
                    g.edge(pick, g.end);
                });
        return GraphAgent.builder(graph).name("desk").build();
    }

    private static AgentServing serving() {
        return AgentServing.of(SERVING, Disruption.class, Option.class).withSpace("desk")
                .withLease(Duration.ofSeconds(5));
    }

    private static FleetAgent<Disruption, Option> caller(TcpFleet.Peer caller) throws InterruptedException {
        FleetAgents agents = FleetAgents.over(caller.group(), caller.identity().peerId())
                .timeout(Duration.ofSeconds(60));
        await(() -> !agents.producing(Option.class).isEmpty(), Duration.ofSeconds(30));
        return agents.agent(SERVING, Disruption.class, Option.class);
    }

    private static AgentInterrupted interruptOf(FleetAgent<Disruption, Option> agent, Disruption input) {
        try {
            agent.result(input);
        } catch (InteractionRequiredException e) {
            assertThat(e.getPayload()).isInstanceOf(AgentInterrupted.class);
            return (AgentInterrupted) e.getPayload();
        }
        throw new AssertionError("the run did not stop for an answer");
    }

    /** Answers a run as a caller does: an AgentResume under a reply tag, and the result under the same tag. */
    private static Object answer(Space space, String runId, String valueJson) {
        return answer(space, runId, valueJson, "");
    }

    /** Answers a run naming the question it answers. */
    private static Object answer(Space space, String runId, String valueJson, String questionId) {
        String reply = UUID.randomUUID().toString();
        space.write(new AgentResume(runId, SERVING, valueJson, questionId), Lease.of(Duration.ofMinutes(5)),
                Map.of(FleetAgent.REPLY_TAG, reply));
        return awaitResult(space, reply);
    }

    private static Object awaitResult(Space space, String reply) {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            for (Class<?> type : new Class<?>[] {Option.class, AgentFailed.class, AgentInterrupted.class}) {
                Optional<?> found = space.read(Template.of(type).whereTag(FleetAgent.REPLY_TAG,
                        Matchers.eq(reply)), Duration.ofMillis(200));
                if (found.isPresent()) {
                    return found.get();
                }
            }
        }
        throw new AssertionError("no result under reply tag " + reply);
    }

    @Test
    @Timeout(120)
    void aCallerAnswersAndAnotherReplicaResumesTheRunAfterAWrongTypedAnswer() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        FleetAgentServer onA = new FleetAgentServer(a.group());
        AutoCloseable servingA = onA.serve(askingForACarrier("A"), serving());

        AgentInterrupted asked = interruptOf(caller(c), new Disruption("T1", "storm"));
        assertThat(asked.question()).isEqualTo("Which carrier for T1?");
        assertThat(asked.answerType()).isEqualTo(Option.class.getName());
        assertThat(asked.answerFrom()).isEqualTo("caller");
        assertThat(onA.stats().interrupts()).isEqualTo(1);
        await(() -> !c.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).isEmpty(), Duration.ofSeconds(15));
        assertThat(c.checkpoints().readAll(Template.of(AgentCheckpoint.class), 10)).singleElement()
                .satisfies(cp -> assertThat(cp.state()).isEqualTo(AgentCheckpoint.INTERRUPTED));

        servingA.close(); // the replica that was asked is gone
        FleetAgentServer onB = new FleetAgentServer(b.group());
        fleet.closeLater(onB.serve(askingForACarrier("B"), serving()));

        Object wrong = answer(c.desk(), asked.runId(), "{\"airline\":42}");
        assertThat(wrong).isInstanceOfSatisfying(AgentFailed.class, f -> assertThat(f.reason())
                .contains(Option.class.getName()).contains("keeps waiting"));

        Object right = answer(c.desk(), asked.runId(), InterruptBridge.json(new Option("T1", "partner")));
        assertThat(right).isEqualTo(new Option("T1", "partner confirmed by B"));
        assertThat(onB.stats().answers()).isEqualTo(1);
        await(() -> c.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).isEmpty(), Duration.ofSeconds(15));
    }

    @Test
    @Timeout(120)
    void anAnswerForARunWithNoLiveCheckpointSaysTheRunExpired() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        fleet.closeLater(new FleetAgentServer(a.group())
                .checkpoints(CheckpointSettings.defaults().withLoadTimeout(Duration.ofMillis(500)))
                .serve(askingForACarrier("A"), serving()));

        Object outcome = answer(a.desk(), SERVING + ":no-such-entry", "{}");
        assertThat(outcome).isInstanceOfSatisfying(AgentFailed.class,
                f -> assertThat(f.reason()).contains("expired"));
    }

    /**
     * SAA-Q-REL-04, a spoiler: the run's writer withholds its interrupt and checkpoint until the replica has taken the
     * answer, as a slow copy of the checkpoint space would. The answer waits for them and resumes the run (REPAIRED);
     * before the load wait it was answered "expired" at once.
     */
    @Test
    @Timeout(120)
    void anAnswerThatArrivesBeforeItsInterruptAndCheckpointWaitsForThem() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        FleetAgentServer onA = new FleetAgentServer(a.group())
                .checkpoints(CheckpointSettings.defaults().withLoadTimeout(Duration.ofSeconds(10)));
        fleet.closeLater(onA.serve(askingForACarrier("A"), serving().withLease(Duration.ofSeconds(30))));
        AgentInterrupted asked = interruptOf(caller(c), new Disruption("T1", "storm"));
        await(() -> !c.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).isEmpty(), Duration.ofSeconds(15));

        Withheld interrupt = withhold(a.checkpoints(), Template.of(AgentInterrupt.class)
                .where("runId", Matchers.eq(asked.runId())));
        Withheld checkpoint = withhold(a.checkpoints(), Template.of(AgentCheckpoint.class)
                .whereTag(SpaceCheckpointStore.RUN_TAG, Matchers.eq(asked.runId())));
        java.util.concurrent.CompletableFuture<Object> answered = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> answer(c.desk(), asked.runId(), InterruptBridge.json(new Option("T1", "partner"))));
        await(() -> c.desk().readAll(Template.of(AgentResume.class), 10).isEmpty(), Duration.ofSeconds(15));

        // The answer is taken; now the entries arrive, in the reverse of their written order.
        interrupt.restore(Duration.ofDays(7));
        checkpoint.restore(Duration.ofDays(7));
        ai.badmonkey.agentspaces.measure.Measure.await("springai-agent.early-answer.repair", Duration.ofSeconds(30),
                answered::isDone);
        assertThat(answered.get()).isEqualTo(new Option("T1", "partner confirmed by A"));
        assertThat(onA.stats().lateCheckpoints()).isZero();
    }

    /**
     * SAA-Q-REL-04, a spoiler: the interrupt is there but its checkpoint is withheld past the load wait. The replica
     * gives the interrupt back and lets the answer's take lapse; once the checkpoint arrives, the answer's next attempt
     * resumes the run (REPAIRED, within one take lease).
     */
    @Test
    @Timeout(120)
    void anAnswerWhoseCheckpointIsLateLapsesAndALaterAttemptResumesTheRun() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        FleetAgentServer onA = new FleetAgentServer(a.group())
                .checkpoints(CheckpointSettings.defaults().withLoadTimeout(Duration.ofMillis(500)));
        fleet.closeLater(onA.serve(askingForACarrier("A"), serving()));
        AgentInterrupted asked = interruptOf(caller(c), new Disruption("T1", "storm"));
        await(() -> !c.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).isEmpty(), Duration.ofSeconds(15));

        Withheld checkpoint = withhold(a.checkpoints(), Template.of(AgentCheckpoint.class)
                .whereTag(SpaceCheckpointStore.RUN_TAG, Matchers.eq(asked.runId())));
        java.util.concurrent.CompletableFuture<Object> answered = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> answer(c.desk(), asked.runId(), InterruptBridge.json(new Option("T1", "partner"))));
        await(() -> onA.stats().lateCheckpoints() >= 1, Duration.ofSeconds(30));
        assertThat(answered).isNotDone();
        assertThat(a.checkpoints().readAll(Template.of(AgentInterrupt.class), 10)).as("the interrupt given back")
                .singleElement();

        checkpoint.restore(Duration.ofDays(7));
        ai.badmonkey.agentspaces.measure.Measure.await("springai-agent.late-checkpoint.repair", Duration.ofSeconds(60),
                answered::isDone);
        assertThat(answered.get()).isEqualTo(new Option("T1", "partner confirmed by A"));
        assertThat(onA.stats().answers()).isEqualTo(1);
    }

    /**
     * Audit 2026-12-05, a spoiler: a replica that claimed the run's question to resume it dies holding the claim. An
     * answer that arrives meanwhile is not refused as stale: while the checkpoint still waits at the question, its take
     * lapses, and once the dead claim lapses a later attempt resumes the run (REPAIRED).
     */
    @Test
    @Timeout(120)
    void anAnswerWhileADeadReplicaHoldsTheQuestionResumesOnceTheClaimLapses() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        TcpFleet.Peer dead = fleet.peer(a.port());
        FleetAgentServer onA = new FleetAgentServer(a.group())
                .checkpoints(CheckpointSettings.defaults().withLoadTimeout(Duration.ofMillis(500)));
        fleet.closeLater(onA.serve(askingForACarrier("A"), serving()));
        AgentInterrupted asked = interruptOf(caller(c), new Disruption("T1", "storm"));
        await(() -> !dead.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).isEmpty(),
                Duration.ofSeconds(15));

        // The dead resumer's claim: taken, never completed or renewed.
        assertThat(dead.checkpoints().take(Template.of(AgentInterrupt.class)
                .where("runId", Matchers.eq(asked.runId())), Lease.of(Duration.ofSeconds(4)), Duration.ofSeconds(5)))
                .isPresent();
        Object answered = answer(c.desk(), asked.runId(), InterruptBridge.json(new Option("T1", "partner")));
        assertThat(answered).isEqualTo(new Option("T1", "partner confirmed by A"));
    }

    /**
     * Only the run's caller (or a replica of the serving) answers it, and an answer names the question it answers: a
     * stranger's answer and an answer to another question are refused, and the run keeps waiting for the right one.
     */
    @Test
    @Timeout(120)
    void aStrangersAnswerAndAnAnswerToAnotherQuestionAreRefused() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        TcpFleet.Peer stranger = fleet.peer(a.port());
        FleetAgentServer onA = new FleetAgentServer(a.group());
        fleet.closeLater(onA.serve(askingForACarrier("A"), serving()));
        AgentInterrupted asked = interruptOf(caller(c), new Disruption("T1", "storm"));
        assertThat(asked.questionId()).isNotEmpty();
        String right = InterruptBridge.json(new Option("T1", "partner"));

        assertThat(answer(stranger.desk(), asked.runId(), right, asked.questionId()))
                .isInstanceOfSatisfying(AgentFailed.class, f -> assertThat(f.reason())
                        .contains("neither called this run nor serves it"));
        assertThat(answer(c.desk(), asked.runId(), right, "an-earlier-question"))
                .isInstanceOfSatisfying(AgentFailed.class, f -> assertThat(f.reason())
                        .contains("a stale answer").contains(asked.questionId()));
        assertThat(answer(c.desk(), asked.runId(), right, asked.questionId()))
                .isEqualTo(new Option("T1", "partner confirmed by A"));
        assertThat(onA.stats().refusedAnswers()).isEqualTo(2);
    }

    /** Entries a spoiler took out of a space, to write back later with the run's tag. */
    private record Withheld(Space space, java.util.List<TakenEntry<?>> taken) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        void restore(Duration lease) {
            for (TakenEntry entry : taken) {
                space.complete(entry, entry.entry(), Lease.of(lease), entry.tags() == null ? Map.of() : entry.tags());
            }
        }
    }

    private static <T> Withheld withhold(Space space, Template<T> template) {
        java.util.List<TakenEntry<?>> taken = new java.util.ArrayList<>();
        Optional<TakenEntry<T>> next;
        while ((next = space.take(template, Lease.of(Duration.ofMinutes(5)), Duration.ofSeconds(2))).isPresent()) {
            taken.add(next.get());
        }
        assertThat(taken).as("entries withheld for " + template).isNotEmpty();
        return new Withheld(space, taken);
    }

    /** A desk: a card in discovery, and asks taken from its space, answered as its issuer. */
    static AssetCard desk(TcpFleet.Peer peer) {
        Map<String, String> access = new LinkedHashMap<>(Map.of("mode", "invoke", "invoke", AssetInvocations.CAPABILITY,
                "invoke-ops", "ask,status,cancel,pending,decide", "deciders", "role:duty-manager", "quorum", "1",
                "decide-within", "PT4H", "space", "desk"));
        AssetCard card = new AssetCard("aspace://" + peer.group().id().value() + "/asset/"
                + peer.identity().peerId().value() + "/approvals", peer.identity().peerId(), peer.group().id(),
                Instant.now(), Duration.ofMinutes(15), "approvals", "desk://approvals", "Duty managers approve rebookings",
                "hitl:approval", "PT5M", Map.of(), access);
        peer.group().discovery().publish(new AdvertisementSigner().sign(card, peer.identity()));
        return card;
    }

    static void decide(TcpFleet.Peer desk, TakenEntry<AssetInvocation> ask, String verdict, String reason) {
        desk.desk().complete(ask, new AssetInvocationResult(1, ask.entry().invocationId(), "approvals", "ask", true,
                Map.of("verdict", verdict, "by", "person:ana", "reason", reason, "argsHash",
                        ask.entry().params().get("argsHash"), "decidedAt", Instant.now().toString()), null),
                Lease.of(Duration.ofMinutes(10)));
    }

    static TakenEntry<AssetInvocation> takeAsk(TcpFleet.Peer desk) {
        return desk.desk().take(Template.of(AssetInvocation.class).where("asset", Matchers.eq("approvals")),
                Lease.of(Duration.ofMinutes(1)), Duration.ofSeconds(30)).orElseThrow(() ->
                new AssertionError("the desk was not asked"));
    }

    @Test
    @Timeout(120)
    void theDesksApprovalResumesWithTheProposalAndAForgedOneIsIgnored() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer d = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        AssetCard card = desk(d);
        await(() -> !a.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty(),
                Duration.ofSeconds(30));
        FleetAgentServer server = new FleetAgentServer(a.group());
        fleet.closeLater(server.serve(approvingAProposal(), serving().withInterruptDesk(card.id(), null)));

        // Only the desk answers, so the fleet call keeps waiting, as an A2A task stays working.
        java.util.concurrent.CompletableFuture<Object> call = callInBackground(caller(c),
                new Disruption("T2", "strike"));
        TakenEntry<AssetInvocation> ask = takeAsk(d);
        assertThat(call).isNotDone();
        assertThat(ask.entry().params().get("question")).contains("\"carrier\":\"partner\"");

        // Someone other than the desk's issuer "approves": ignored, and counted.
        c.desk().write(new AssetInvocationResult(1, ask.entry().invocationId(), "approvals", "ask", true,
                Map.of("verdict", "approved", "by", "person:mallory"), null), Lease.of(Duration.ofMinutes(5)));
        await(() -> server.stats().forgedDecisions() >= 1, Duration.ofSeconds(30));
        assertThat(server.stats().answers()).isZero();

        decide(d, ask, "approved", "fine");
        assertThat(call.get(60, TimeUnit.SECONDS)).isEqualTo(new Option("T2", "partner booked"));
    }

    /** A fleet call on its own thread: its output, or the exception it ended with. */
    private static java.util.concurrent.CompletableFuture<Object> callInBackground(
            FleetAgent<Disruption, Option> agent, Disruption input) {
        java.util.concurrent.CompletableFuture<Object> outcome = new java.util.concurrent.CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                outcome.complete(agent.result(input).output());
            } catch (RuntimeException e) {
                outcome.complete(e);
            }
        });
        return outcome;
    }

    @Test
    @Timeout(120)
    void aRejectionEndsTheRunAndOnRejectResumeAnswersFalseToAYesOrNoQuestion() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer d = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        AssetCard card = desk(d);
        await(() -> !a.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty(),
                Duration.ofSeconds(30));
        AutoCloseable failing = new FleetAgentServer(a.group())
                .serve(approvingAProposal(), serving().withInterruptDesk(card.id(), Duration.ofHours(1)));
        java.util.concurrent.CompletableFuture<Object> first = callInBackground(caller(c),
                new Disruption("T3", "storm"));
        decide(d, takeAsk(d), "rejected", "too dear");
        assertThat(first.get(60, TimeUnit.SECONDS)).isInstanceOfSatisfying(RuntimeException.class,
                f -> assertThat(f).hasRootCauseInstanceOf(FleetCallException.class)
                        .hasStackTraceContaining("rejected by person:ana: too dear"));
        failing.close();

        fleet.closeLater(new FleetAgentServer(a.group())
                .serve(askingYesOrNo(), serving().withInterruptDesk(card.id(), null).withOnReject("resume")));
        java.util.concurrent.CompletableFuture<Object> second = callInBackground(caller(c),
                new Disruption("T1", "storm"));
        TakenEntry<AssetInvocation> yesOrNo = takeAsk(d);
        await(() -> a.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).stream()
                .anyMatch(i -> i.answerType().equals(Boolean.class.getName())), Duration.ofSeconds(15));
        decide(d, yesOrNo, "rejected", "no");
        assertThat(second.get(60, TimeUnit.SECONDS)).isEqualTo(new Option("T1", "own"));
    }

    @Test
    @Timeout(120)
    void aFleetCallInsideAnotherRunInterruptsItAndItsResumeAnswersTheRemoteRun() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer c = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(a.group()).serve(askingForACarrier("A"), serving()));

        // The caller's own agent: note, then the fleet's desk as a sub-agent, checkpointed in memory.
        FleetAgent<Disruption, Option> remote = caller(c);
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> note = Node.builder("note").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> d).build();
                    Node<Disruption, Option> rebook = AgentNodes.subAgent("rebook", remote);
                    g.edge(g.start, note);
                    g.edge(note, rebook);
                    g.edge(rebook, g.end);
                });
        Agent<Disruption, Option> travelDesk = GraphAgent.builder(graph).name("travel")
                .enable(new CheckpointFeature(new InMemoryCheckpointStore())).build();
        RunIdentification run = new RunIdentification("trip-9", "travel-run-1");

        assertThatThrownBy(() -> travelDesk.result(new Disruption("T1", "storm"), run))
                .isInstanceOfSatisfying(InteractionRequiredException.class, e ->
                        assertThat(((AgentInterrupted) e.getPayload()).question()).isEqualTo("Which carrier for T1?"));

        Option done = travelDesk.resumeResult(run, new Option("T1", "partner")).output();
        assertThat(done).isEqualTo(new Option("T1", "partner confirmed by A"));
    }

    /**
     * Audit 2026-12-05: only the desk answers a desk-only run. A caller's own answer is refused and the run keeps
     * waiting, and the desk's approval then resumes it (SAA-H-02).
     */
    @Test
    @Timeout(120)
    void aCallersOwnAnswerToADeskOnlyRunIsRefusedAndTheDeskStillDecides() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer d = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        AssetCard card = desk(d);
        await(() -> !a.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty(),
                Duration.ofSeconds(30));
        fleet.closeLater(new FleetAgentServer(a.group())
                .serve(approvingAProposal(), serving().withInterruptDesk(card.id(), null)));
        java.util.concurrent.CompletableFuture<Object> call = callInBackground(caller(c),
                new Disruption("T4", "storm"));
        TakenEntry<AssetInvocation> ask = takeAsk(d);
        await(() -> !c.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).isEmpty(), Duration.ofSeconds(15));
        String runId = c.checkpoints().readAll(Template.of(AgentInterrupt.class), 10).get(0).runId();

        Object self = answer(c.desk(), runId, InterruptBridge.json(new Option("T4", "my own pick")));
        assertThat(self).isInstanceOfSatisfying(AgentFailed.class, f -> assertThat(f.reason())
                .contains("only the desk").contains("keeps waiting"));
        assertThat(call).isNotDone();

        decide(d, ask, "approved", "fine");
        assertThat(call.get(60, TimeUnit.SECONDS)).isEqualTo(new Option("T4", "partner booked"));
    }

    /**
     * Audit 2026-12-05: a yes-or-no question asked by a run that a served run calls on the fleet reaches the caller
     * typed as the inner run expects, so {@code true} answers it through the outer run.
     */
    @Test
    @Timeout(120)
    void aNestedYesOrNoQuestionKeepsItsTypeThroughAServedOuterRun() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        fleet.closeLater(new FleetAgentServer(b.group()).serve(askingYesOrNo(),
                AgentServing.of("over-fare", Disruption.class, Option.class).withSpace("desk")
                        .withLease(Duration.ofSeconds(5))));
        FleetAgents onA = FleetAgents.over(a.group(), a.identity().peerId()).timeout(Duration.ofSeconds(60));
        await(() -> !a.group().discovery().find(ai.badmonkey.agentspaces.api.ad.AgentCard.class,
                x -> x.agent().localName().equals("over-fare")).isEmpty(), Duration.ofSeconds(30));
        Agent<Disruption, Option> inner = onA.agent("over-fare", Disruption.class, Option.class);
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> note = Node.builder("note").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> d).build();
                    Node<Disruption, Option> ask = AgentNodes.subAgent("ask", inner);
                    g.edge(g.start, note);
                    g.edge(note, ask);
                    g.edge(ask, g.end);
                });
        fleet.closeLater(new FleetAgentServer(a.group())
                .serve(GraphAgent.builder(graph).name("outer").build(), serving()));
        await(() -> !c.group().discovery().find(ai.badmonkey.agentspaces.api.ad.AgentCard.class,
                x -> x.agent().localName().equals(SERVING)).isEmpty(), Duration.ofSeconds(30));

        AgentInterrupted asked = interruptOf(caller(c), new Disruption("T1", "storm"));
        assertThat(asked.question()).isEqualTo("Rebook T1 at 340 EUR over fare?");
        assertThat(asked.answerType()).isEqualTo(Boolean.class.getName());
        assertThat(answer(c.desk(), asked.runId(), "true")).isEqualTo(new Option("T1", "partner"));
    }

    /** A run's later result carries the original call's reply tag; find it by the run's interrupt. */
    private static Object awaitResultOfRun(Space space, String runId) {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        String reply = null;
        while (reply == null && System.nanoTime() < deadline) {
            reply = space.readAllEntries(Template.of(AgentInterrupted.class), 100).stream()
                    .filter(e -> e.value().runId().equals(runId)).map(e -> e.tags().get(FleetAgent.REPLY_TAG))
                    .findFirst().orElse(null);
        }
        assertThat(reply).as("the interrupted answer's reply tag").isNotNull();
        String tag = reply;
        while (System.nanoTime() < deadline) {
            for (Class<?> type : new Class<?>[] {Option.class, AgentFailed.class}) {
                Optional<?> found = space.read(Template.of(type).whereTag(FleetAgent.REPLY_TAG, Matchers.eq(tag)),
                        Duration.ofMillis(200));
                if (found.isPresent()) {
                    return found.get();
                }
            }
        }
        throw new AssertionError("run " + runId + " gave no result");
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
