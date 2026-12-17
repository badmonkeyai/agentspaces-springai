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
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocation;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocationResult;
import ai.badmonkey.agentspaces.connect.hitl.Hitl;
import ai.badmonkey.agentspaces.connect.hitl.HitlApprovalVerifier;
import ai.badmonkey.agentspaces.connect.hitl.HitlTickets;
import ai.badmonkey.agentspaces.constraints.ApprovalBinding;
import ai.badmonkey.agentspaces.constraints.Constraint;
import ai.badmonkey.agentspaces.constraints.ConstraintGate;
import ai.badmonkey.agentspaces.constraints.Vocabulary;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * srad/springai-callback-updates.md SCU-S-05, S-06 with phase 2's gate, end to end over TCP: a rule that names a desk
 * says a 180 EUR refund needs a person; the interrupt asks that desk about that very refund (a bound ask); the desk
 * approves with a single-use ticket; the resumed run's settle step finds the talked-up 1,800 refused as a mismatch, the
 * approved 180 admitted, and the same approval refused the second time. The model desk's moments 3 and 4b in small.
 */
class RuleApprovalFlowTest {

    public record Claim(String caseId, String order, long amount) {
    }

    public record Refund(String caseId, String order, long amount, String approval) {
    }

    public record Settled(String outcome) {
    }

    private static final String SERVING = "refund-desk";
    private final TcpFleet fleet = new TcpFleet();
    private ConstraintGate gate;
    private LocalSpace constraints;

    @AfterEach
    void tearDown() throws Exception {
        if (gate != null) {
            gate.close();
        }
        if (constraints != null) {
            constraints.close();
        }
        fleet.close();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Agent<Claim, Settled> refundDesk() {
        Graph<Claim, Settled> graph = Graph.builder().inputType(Claim.class).outputType(Settled.class).build(g -> {
            Node<Claim, RuleCheck<Claim>> check = RuleNodes.check("approve-check", Claim.class, () -> gate,
                    c -> new Refund(c.caseId(), c.order(), c.amount(), ""), null);
            Node<RuleCheck<Claim>, RuleApproval> approve = (Node) AgentNodes.interrupt("approve", RuleCheck.class,
                    RuleApproval.class, rc -> rc);
            Node<RuleApproval, Settled> settle = Node.builder("settle").inputType(RuleApproval.class).outputType(Settled.class)
                    .action(a -> {
                        // the tool peer's judgement of what a fooled model, then an honest one, then a replay would write
                        String talkedUp = gate.beforeResult(new Refund("c-1", "B-220", 1800, a.approvalId()), null, Map.of()).kind();
                        ConstraintGate.Decision honest = gate.beforeResult(new Refund("c-1", "B-220", 180, a.approvalId()), null, Map.of());
                        String replay = gate.beforeResult(new Refund("c-1", "B-220", 180, a.approvalId()), null, Map.of()).kind();
                        return new Settled(talkedUp + "," + (honest.admitted() ? "admitted" : honest.kind()) + "," + replay);
                    }).build();
            g.edge(g.start, check);
            g.edge(check, approve);
            g.edge(approve, settle);
            g.edge(settle, g.end);
        });
        return GraphAgent.builder(graph).name("refunds").build();
    }

    @Test
    @Timeout(180)
    void aRuleAsksItsDeskAboutTheDraftAndTheApprovalAdmitsThatRefundOnce() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer d = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        AssetCard card = InterruptFlowTest.desk(d);
        await(() -> !a.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty());

        // the rule book on the serving peer: a Refund over 100 needs the card's desk to approve that very refund
        constraints = LocalSpace.builder("constraints", a.identity().agent("rules")).build();
        Vocabulary v = new Vocabulary(1, "refunds", 1, "h1", Map.of());
        constraints.write(v, Lease.of(Duration.ofDays(1)), v.tags());
        Constraint rule = new Constraint(1, "refunds", 1, "r1", Constraint.PRECEDENCE, "", List.of(), "Refund", List.of("amount>100"),
                0, "", "field:caseId", List.of("gate", "approval"), Map.of(), card.id());
        constraints.write(rule, Lease.of(Duration.ofDays(1)), rule.tags("h1"));
        gate = ConstraintGate.attach(constraints, null, "constraints", InstantSource.system(), "a")
                .require("refunds", List.of("Refund"));
        gate.approvals(new HitlApprovalVerifier(() -> a.group().discovery().find(AssetCard.class, x -> true),
                () -> a.group().runtime().advertisement().membershipPolicy(), null,
                desk -> a.group().space(Hitl.spaceOf(desk)), InstantSource.system(), Duration.ofSeconds(2)));

        // the serving names no desk: the rule does
        fleet.closeLater(new FleetAgentServer(a.group()).serve(refundDesk(),
                AgentServing.of(SERVING, Claim.class, Settled.class).withSpace("desk").withLease(Duration.ofSeconds(5))));
        FleetAgents agents = FleetAgents.over(c.group(), c.identity().peerId()).timeout(Duration.ofSeconds(120));
        await(() -> !agents.producing(Settled.class).isEmpty());
        FleetAgent<Claim, Settled> caller = agents.agent(SERVING, Claim.class, Settled.class);
        CompletableFuture<Object> call = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                call.complete(caller.result(new Claim("c-1", "B-220", 180)).output());
            } catch (RuntimeException e) {
                call.complete(e);
            }
        });

        TakenEntry<AssetInvocation> ask = InterruptFlowTest.takeAsk(d);
        Map<String, String> params = ask.entry().params();
        assertThat(params.get(Hitl.ACTION)).isEqualTo("entry:Refund");
        assertThat(params.get(Hitl.ARGS_HASH)).as("the desk is asked about the draft itself")
                .isEqualTo(ApprovalBinding.hashOf(new Refund("c-1", "B-220", 180, ""), null));
        assertThat(params.get(Hitl.QUESTION)).startsWith("Approve Refund").contains("\"amount\":180");
        assertThat(call).isNotDone();

        // review finding 10: the caller answering a rule's approval itself is refused, whatever answer-from says
        await(() -> !a.group().space("checkpoints").readAll(
                ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupt.class), 10).isEmpty());
        AgentInterrupt waiting = a.group().space("checkpoints").readAll(
                ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupt.class), 10).get(0);
        String reply = java.util.UUID.randomUUID().toString();
        c.group().space("desk").write(new AgentResume(waiting.runId(), SERVING,
                InterruptBridge.json(new RuleApproval("made-up", true, "me", "")), waiting.questionId()),
                Lease.of(Duration.ofMinutes(5)), Map.of(FleetAgent.REPLY_TAG, reply));
        await(() -> !c.group().space("desk").readAll(ai.badmonkey.agentspaces.api.space.Template.of(AgentFailed.class)
                .whereTag(FleetAgent.REPLY_TAG, ai.badmonkey.agentspaces.api.space.Matchers.eq(reply)), 1).isEmpty());
        assertThat(call).as("the run keeps waiting for its desk").isNotDone();

        // the desk approves, as its issuer, with a single-use ticket
        Instant now = Instant.now();
        Map<String, String> result = new LinkedHashMap<>(Map.of(Hitl.VERDICT, Hitl.APPROVED, Hitl.BY, "person:ana",
                Hitl.ARGS_HASH, params.get(Hitl.ARGS_HASH), Hitl.DECIDED_AT, now.toString(),
                Hitl.VALID_UNTIL, now.plusSeconds(3600).toString(), Hitl.TICKET, "true"));
        AssetInvocationResult decision = new AssetInvocationResult(1, ask.entry().invocationId(), "approvals", "ask", true, result, null);
        HitlTickets.issue(d.desk(), Hitl.Decision.of(decision), InstantSource.system());
        d.desk().complete(ask, decision, Lease.of(Duration.ofMinutes(10)));

        Object outcome;
        try {
            outcome = call.get(120, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            // say what the serving peer saw, so a timeout is a finding and not a mystery
            throw new AssertionError("no answer in 120 s; on the serving peer: interrupts "
                    + a.group().space("checkpoints").readAll(
                            ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupt.class), 10)
                    + "; decisions " + a.group().space("desk").readAll(
                            ai.badmonkey.agentspaces.api.space.Template.of(AssetInvocationResult.class), 10)
                    + "; tickets " + a.group().space("desk").readAll(
                            ai.badmonkey.agentspaces.api.space.Template.of(ai.badmonkey.agentspaces.connect.hitl.ApprovalTicket.class), 10)
                    + "; desk card seen " + !a.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty(), e);
        }
        assertThat(outcome).as("the run resumed and settled").isInstanceOf(Settled.class);
        assertThat(((Settled) outcome).outcome()).isEqualTo("approval-mismatch,admitted,approval-used");
    }

    /**
     * srad/springai-callback-updates.md §10.11 (found by the model desk): the replica that asked the rule's desk leaves
     * before the person decides; the other replica, whose serving names no desk either, still turns the decision into
     * the resume and finishes the run.
     */
    @Test
    @Timeout(180)
    void whenTheReplicaThatAskedLeavesTheOtherResumesTheRunOnTheDesksDecision() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer b = fleet.peer(a.port());
        TcpFleet.Peer d = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        AssetCard card = InterruptFlowTest.desk(d);
        await(() -> !a.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty()
                && !b.group().discovery().find(AssetCard.class, x -> x.id().equals(card.id())).isEmpty());
        constraints = LocalSpace.builder("constraints", a.identity().agent("rules")).build();
        Vocabulary v = new Vocabulary(1, "refunds", 1, "h1", Map.of());
        constraints.write(v, Lease.of(Duration.ofDays(1)), v.tags());
        Constraint rule = new Constraint(1, "refunds", 1, "r1", Constraint.PRECEDENCE, "", List.of(), "Refund",
                List.of("amount>100"), 0, "", "field:caseId", List.of("gate", "approval"), Map.of(), card.id());
        constraints.write(rule, Lease.of(Duration.ofDays(1)), rule.tags("h1"));
        gate = ConstraintGate.attach(constraints, null, "constraints", InstantSource.system(), "a")
                .require("refunds", List.of("Refund"));
        gate.approvals(new HitlApprovalVerifier(() -> a.group().discovery().find(AssetCard.class, x -> true),
                () -> a.group().runtime().advertisement().membershipPolicy(), null,
                desk -> a.group().space(Hitl.spaceOf(desk)), InstantSource.system(), Duration.ofSeconds(2)));

        AgentServing serving = AgentServing.of(SERVING, Claim.class, Settled.class).withSpace("desk")
                .withLease(Duration.ofSeconds(5));
        FleetAgentServer onA = new FleetAgentServer(a.group());
        FleetAgentServer onB = new FleetAgentServer(b.group());
        fleet.closeLater(onA.serve(refundDesk(), serving));
        fleet.closeLater(onB.serve(refundDesk(), serving));
        FleetAgents agents = FleetAgents.over(c.group(), c.identity().peerId()).timeout(Duration.ofSeconds(120));
        await(() -> !agents.producing(Settled.class).isEmpty());
        CompletableFuture<Object> call = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                call.complete(agents.agent(SERVING, Claim.class, Settled.class)
                        .result(new Claim("c-1", "B-220", 180)).output());
            } catch (RuntimeException e) {
                call.complete(e);
            }
        });
        TakenEntry<AssetInvocation> ask = InterruptFlowTest.takeAsk(d);

        // the replica that wrote the interrupt leaves; the other one is the only one left to resume
        await(() -> !a.group().space("checkpoints").readAllIssued(
                ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupt.class), 10).isEmpty());
        String asker = a.group().space("checkpoints").readAllIssued(
                ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupt.class), 10).get(0).issuer().peer().value();
        boolean askedOnA = asker.equals(a.identity().peerId().value());
        (askedOnA ? onA : onB).leave(SERVING, Duration.ofSeconds(5));

        Instant now = Instant.now();
        Map<String, String> result = new LinkedHashMap<>(Map.of(Hitl.VERDICT, Hitl.APPROVED, Hitl.BY, "person:ana",
                Hitl.ARGS_HASH, ask.entry().params().get(Hitl.ARGS_HASH), Hitl.DECIDED_AT, now.toString(),
                Hitl.VALID_UNTIL, now.plusSeconds(3600).toString(), Hitl.TICKET, "true"));
        AssetInvocationResult decision = new AssetInvocationResult(1, ask.entry().invocationId(), "approvals", "ask", true,
                result, null);
        HitlTickets.issue(d.desk(), Hitl.Decision.of(decision), InstantSource.system());
        long decided = System.nanoTime();
        d.desk().complete(ask, decision, Lease.of(Duration.ofMinutes(10)));

        Object outcome = call.get(120, TimeUnit.SECONDS);
        Duration toResult = Duration.ofNanos(System.nanoTime() - decided);
        System.out.println("measured: decision -> result on the other replica " + toResult.toMillis() + " ms");
        assertThat(outcome).as("the other replica resumed and settled").isInstanceOf(Settled.class);
        // the other replica was up before the interrupt was written: it heard of it when it was written, not at its
        // next 30 s sweep (a mechanism check, not a timing goal)
        assertThat(toResult).as("heard on the interrupt's write, not the next sweep").isLessThan(Duration.ofSeconds(20));
        assertThat(((Settled) outcome).outcome()).isEqualTo("approval-mismatch,admitted,approval-used");
        assertThat((askedOnA ? onB : onA).stats().runs()).as("the other replica ran the resume").isPositive();
    }

    /** The same desk with the typed approval step, settling the amount as approved (an edit, when there is one). */
    private Agent<Claim, Settled> roleDesk() {
        Graph<Claim, Settled> graph = Graph.builder().inputType(Claim.class).outputType(Settled.class).build(g -> {
            Node<Claim, RuleCheck<Claim>> check = RuleNodes.check("approve-check", Claim.class, () -> gate,
                    c -> new Refund(c.caseId(), c.order(), c.amount(), ""), null);
            Node<RuleCheck<Claim>, RuleApproval> approve = RuleNodes.approve("approve", Claim.class);
            Node<RuleApproval, Settled> settle = Node.builder("settle").inputType(RuleApproval.class).outputType(Settled.class)
                    .action(a -> {
                        long amount = ((Number) a.orDraft("amount", 180L)).longValue();
                        // the tool peer's judgement: the refund as first drafted, as approved, and the replay
                        String asDrafted = gate.beforeResult(new Refund("c-1", "B-220", 180, a.approvalId()), null, Map.of()).kind();
                        ConstraintGate.Decision approved = gate.beforeResult(new Refund("c-1", "B-220", amount, a.approvalId()), null, Map.of());
                        String replay = gate.beforeResult(new Refund("c-1", "B-220", amount, a.approvalId()), null, Map.of()).kind();
                        return new Settled(amount + ":" + asDrafted + "," + (approved.admitted() ? "admitted" : approved.kind())
                                + "," + replay);
                    }).build();
            g.edge(g.start, check);
            g.edge(check, approve);
            g.edge(approve, settle);
            g.edge(settle, g.end);
        });
        return GraphAgent.builder(graph).name("refunds").build();
    }

    /**
     * srad/springai-callback-updates.md §10.16 (SCU-R-09, S-11 to S-14): a rule that names a role is decided by a holder of
     * it, with no desk. A decision by someone without the role is ignored and the run keeps waiting; the holder edits the
     * amount and approves, the run resumes, and the approval admits exactly the edited refund, once.
     */
    @Test
    @Timeout(180)
    void aRuleThatNamesARoleIsDecidedByAHolderWhoMayEditTheDraft() throws Exception {
        TcpFleet.Peer a = fleet.peer(0);
        TcpFleet.Peer lead = fleet.peer(a.port());
        TcpFleet.Peer c = fleet.peer(a.port());
        // the rules' space is the replicated desk space here: the rule book, and the role holders' decisions
        ai.badmonkey.agentspaces.api.space.Space rules = a.group().space("desk");
        Vocabulary v = new Vocabulary(1, "refunds", 1, "h1", Map.of());
        rules.write(v, Lease.of(Duration.ofDays(1)), v.tags());
        Constraint rule = new Constraint(1, "refunds", 1, "r1", Constraint.PRECEDENCE, "", List.of(), "Refund",
                List.of("amount>100"), 0, "", "field:caseId", List.of("gate", "approval"), Map.of(), "role:refund-lead");
        rules.write(rule, Lease.of(Duration.ofDays(1)), rule.tags("h1"));
        gate = ConstraintGate.attach(rules, null, "desk", InstantSource.system(), "a").require("refunds", List.of("Refund"));
        // the group's warrants, as the gate reads them: only the lead's peer holds refund-lead
        gate.roles(agent -> java.util.Optional.of(agent.peer().equals(lead.identity().peerId())
                ? java.util.Set.of("member", "refund-lead") : java.util.Set.of("member")), a.identity().agent("tools"));
        gate.approvals(ai.badmonkey.agentspaces.constraints.ApprovalVerifier.byApprover(null,
                new ai.badmonkey.agentspaces.connect.hitl.RoleApprovalVerifier(rules, gate::rolesOf, InstantSource.system(),
                        Duration.ofSeconds(2))));
        a.group().binder().constraintGate(gate);

        FleetAgentServer server = new FleetAgentServer(a.group());
        fleet.closeLater(server.serve(roleDesk(), AgentServing.of(SERVING, Claim.class, Settled.class).withSpace("desk")
                .withLease(Duration.ofSeconds(5))));
        FleetAgents agents = FleetAgents.over(c.group(), c.identity().peerId()).timeout(Duration.ofSeconds(120));
        await(() -> !agents.producing(Settled.class).isEmpty());
        CompletableFuture<Object> call = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                call.complete(agents.agent(SERVING, Claim.class, Settled.class).result(new Claim("c-1", "B-220", 180)).output());
            } catch (RuntimeException e) {
                call.complete(e);
            }
        });

        // the question waits for the role, not for a desk
        await(() -> !RoleDecisions.waiting(lead.group().space("checkpoints"), "refund-lead").isEmpty());
        AgentInterrupt question = RoleDecisions.waiting(lead.group().space("checkpoints"), "refund-lead").get(0);
        assertThat(question.desk()).isEqualTo("role:refund-lead");
        assertThat(question.question()).startsWith("Approve Refund").contains("\"amount\":180");

        // someone without the role decides: the bridge ignores it, and the run keeps waiting
        RoleDecisions.decide(c.group().space("desk"), question, "person:mallory", true, Map.of(), "");
        await(() -> server.stats().forgedDecisions() >= 1);
        assertThat(call).as("a decision by a non-holder does not resume the run").isNotDone();

        // the holder edits the amount and approves: the run settles the edited refund, once
        RoleDecisions.decide(lead.group().space("desk"), question, "person:lead", true, Map.of("amount", 150), "partial");
        Object outcome = call.get(120, TimeUnit.SECONDS);
        assertThat(outcome).as("the run resumed and settled").isInstanceOf(Settled.class);
        assertThat(((Settled) outcome).outcome()).isEqualTo("150:approval-mismatch,admitted,approval-used");
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met in 60 s");
            }
            Thread.sleep(50);
        }
    }
}
