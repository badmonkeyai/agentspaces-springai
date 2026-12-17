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

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.agent.Tagged;
import ai.badmonkey.agentspaces.api.ad.AssetCard;
import ai.badmonkey.agentspaces.api.ad.GroupAdvertisement;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.SpaceEvent;
import ai.badmonkey.agentspaces.api.space.Subscription;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocation;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocationResult;
import ai.badmonkey.agentspaces.connect.hitl.Hitl;
import ai.badmonkey.agentspaces.connect.hitl.HitlClient;
import org.springframework.ai.agent.InteractionRequiredException;
import org.springframework.ai.graph.Node;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Takes a served run's interrupt to whoever answers it, and a desk's decision back to the run
 * (srad/agentspaces-springai-agent.md §3.5, SAA-H-01, H-02, H-06).
 *
 * <p>On an interrupt the bridge keeps the run's checkpoint as {@code interrupted}, writes an {@link AgentInterrupt}
 * beside it, asks the serving's desk through {@link HitlClient} when one is named, and answers the take with
 * {@link AgentInterrupted}, so the caller sees the run waiting. Every replica serving the agent watches the desk's
 * space; the first to see the desk's issuer decide turns the decision into an {@link AgentResume} by the table of
 * §3.5, and a result from any other writer is ignored and counted. A desk that cannot be resolved under the trust rule
 * ends the run with {@link AgentFailed}: a run meant for a person is never handed to its caller instead.
 */
final class InterruptBridge implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(InterruptBridge.class.getName());
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Answers are checked against the resume type: every component present, nothing it does not name. */
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();
    private static final Duration GRACE = Duration.ofMinutes(5);
    private static final Duration SWEEP = Duration.ofSeconds(30);
    private static final Lease RESULT_LEASE = Lease.of(Duration.ofMinutes(10));

    private final AgentSpaces.GroupContext group;
    private final AgentServing serving;
    private final CheckpointCompatibility compatibility;
    private final Space interrupts;
    private final Space servingSpace;
    private final Duration interruptedLease;
    private final HitlClient.Trust trust;
    private final AtomicLong forged;
    private final AtomicLong refused;
    /** One subscription per space decisions are written in: each desk's, and the rules' space for roles. */
    private final java.util.Map<Space, Subscription> decisions = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile ScheduledExecutorService sweeper;
    private volatile Subscription newInterrupts;
    private volatile java.util.function.BooleanSupplier active = () -> true;

    InterruptBridge(AgentSpaces.GroupContext group, AgentServing serving, CheckpointCompatibility compatibility,
                    Space interrupts, Space servingSpace, Duration interruptedLease, HitlClient.Trust trust,
                    AtomicLong forged, AtomicLong refused) {
        this.group = group;
        this.serving = serving;
        this.compatibility = compatibility;
        this.interrupts = Objects.requireNonNull(interrupts, "interrupts");
        this.servingSpace = Objects.requireNonNull(servingSpace, "servingSpace");
        this.interruptedLease = interruptedLease;
        this.trust = trust == null ? HitlClient.Trust.openCore() : trust;
        this.forged = forged;
        this.refused = refused;
    }

    /**
     * Believes interrupts only from these writers (the serving's replicas), so a member cannot forge a waiting
     * interrupt naming itself as the desk's issuer (SAA-H-02).
     */
    InterruptBridge writers(java.util.function.Predicate<ai.badmonkey.agentspaces.common.id.AgentId> trusted) {
        this.writers = Objects.requireNonNull(trusted, "trusted");
        return this;
    }

    // ---------------------------------------------------------------- the interrupt

    /** What an interrupt resumes with, and how an answer becomes it. */
    private volatile java.util.function.Predicate<ai.badmonkey.agentspaces.common.id.AgentId> writers =
            writer -> true;

    record Shape(String name, Class<?> type) {
    }

    /** The shape of an interrupt a rule asked for (srad/springai-callback-updates.md SCU-S-06). */
    static final String RULE_APPROVAL = "rule-approval";

    /**
     * Records a run's interrupt, asks the desk, and answers the take (SAA-H-01).
     *
     * @return the take's result: {@link AgentInterrupted}, or {@link AgentFailed} when the run cannot wait
     */
    Tagged<?> interrupted(InteractionRequiredException e, String runId, String sessionId,
                          Map<String, String> replyTags, SpaceCheckpointStore store, String caller) {
        Object payload = e.getPayload();
        Shape shape;
        String payloadJson;
        String question;
        String answerType;
        if (payload instanceof AgentInterrupted remote) {
            // A fleet call inside this run stopped for an answer: ask the remote run's own question, typed as the
            // remote run expects its answer; resuming sends the answer on to it.
            shape = remoteShape(remote.answerType());
            payloadJson = remote.payloadJson();
            question = remote.question();
            answerType = remote.answerType();
        } else {
            shape = shapeOf(e.getPath(), payload);
            payloadJson = json(payload);
            question = payload instanceof String text ? text : payloadJson;
            answerType = shape.type() == null ? "" : shape.type().getName();
        }
        if (store == null) {
            return failed(runId, replyTags, "the agent asked for input (" + question + "), and an interrupted run"
                    + " needs checkpoints to resume; turn checkpoints on for the serving");
        }
        String deskId = "";
        String deskIssuer = "";
        String askId = "";
        Duration keep = interruptedLease;
        // SCU-S-06: a rule's approval goes to the desk the rule names (else the serving's), always to a desk, and asks
        // about the very draft the rule judged, so the desk's decision binds to that entry and nothing else
        boolean rule = RULE_APPROVAL.equals(shape.name());
        RuleCheck<?> check = rule && payload instanceof RuleCheck<?> rc ? rc : null;
        if (rule && check == null) {
            store.delete(new org.springframework.ai.agent.RunIdentification(sessionId, runId));
            return failed(runId, replyTags, "a rule approval interrupt takes the RuleCheck the rule node returned as its"
                    + " payload, not " + (payload == null ? "null" : payload.getClass().getName()));
        }
        String deskRef = check != null && !check.desk().isEmpty() ? check.desk() : serving.interruptDesk();
        if (rule && deskRef.isEmpty()) {
            store.delete(new org.springframework.ai.agent.RunIdentification(sessionId, runId));
            return failed(runId, replyTags, "the rule asks for an approval, and neither the rule nor the serving names a"
                    + " desk to ask");
        }
        if (check != null) {
            question = RuleNodes.question(check);
        }
        boolean byRole = check != null && ai.badmonkey.agentspaces.constraints.Constraint.namesRole(deskRef);
        if (byRole) {
            // §10.16, SCU-S-12: a role decides, and no desk is asked. A holder of the role writes a decision on this
            // question in the rules' space; the bridge turns it into the resume as it does a desk's
            Optional<Space> rules = rulesSpace();
            if (rules.isEmpty()) {
                store.delete(new org.springframework.ai.agent.RunIdentification(sessionId, runId));
                return failed(runId, replyTags, "the rule asks a holder of " + deskRef + ", and this peer has no rule"
                        + " gate whose space would hold the decision");
            }
            watch(rules.get()); // before the interrupt, so a decision cannot slip past
            deskId = deskRef;
            askId = java.util.UUID.randomUUID().toString();
            keep = (serving.interruptWithin() == null ? interruptedLease : serving.interruptWithin()).plus(GRACE);
        } else if (!deskRef.isEmpty() && (rule || !serving.answerFrom().equals("caller"))) {
            HitlClient.Resolution resolution = HitlClient.resolve(deskRef,
                    group.discovery().find(AssetCard.class, Hitl::isDesk), membershipPolicy(), trust);
            if (!resolution.ok()) {
                store.delete(new org.springframework.ai.agent.RunIdentification(sessionId, runId));
                return failed(runId, replyTags, "the agent asked for input, and its desk "
                        + deskRef + " cannot be asked: " + resolution.refusal());
            }
            AssetCard desk = resolution.desk();
            Space deskSpace;
            try {
                deskSpace = group.space(Hitl.spaceOf(desk));
            } catch (IllegalArgumentException missing) {
                store.delete(new org.springframework.ai.agent.RunIdentification(sessionId, runId));
                return failed(runId, replyTags, "the desk " + desk.id() + " takes asks in space '"
                        + Hitl.spaceOf(desk) + "', which group '" + group.name() + "' has not opened");
            }
            AssetInvocation ask = HitlClient.ask(desk, check != null
                    ? Hitl.boundAsk(check.draft(), check.wireType(), question, serving.name(), serving.interruptWithin(), runId)
                    : new HitlClient.Ask(serving.name() + "#interrupt",
                    payloadJson, question, "", serving.name(), caller == null ? "" : caller,
                    serving.interruptWithin(), runId));
            Duration within = Duration.parse(ask.params().get(Hitl.WITHIN));
            keep = within.plus(GRACE);
            watch(deskSpace); // before the ask, so its decision cannot slip past
            deskSpace.write(ask, Lease.of(keep));
            deskId = desk.id();
            deskIssuer = desk.issuer().value();
            askId = ask.invocationId();
        }
        String questionId = askId.isEmpty() ? java.util.UUID.randomUUID().toString() : askId;
        AgentInterrupt interrupt = new AgentInterrupt(runId, serving.name(), sessionId, e.getPath(), question,
                payloadJson, answerType, shape.name(), deskId, deskIssuer, askId, AgentInterrupt.WAITING,
                serving.onReject(), replyTags, Instant.now(), questionId);
        if (!store.markInterrupted(runId, keep)) {
            // no checkpoint was saved before the question, so no answer could resume the run
            cancelAsk(interrupt);
            return failed(runId, replyTags, "the agent asked for input (" + question + ") in its first step,"
                    + " before any checkpoint was saved, so no answer could resume the run; put a step before the"
                    + " question");
        }
        interrupts.write(interrupt, Lease.of(keep), Map.of(SpaceCheckpointStore.RUN_TAG, runId));
        LOG.log(System.Logger.Level.INFO, runId + ": interrupted at " + e.getPath() + "; "
                + (deskId.isEmpty() ? "the caller answers" : "asked desk " + deskId) + " (kept " + keep + ")");
        return Tagged.of(new AgentInterrupted(runId, serving.name(), question, answerType, payloadJson,
                deskId.isEmpty() ? "caller" : byRole ? deskId : rule ? "desk" : serving.answerFrom(), deskId, questionId),
                replyTags);
    }

    /** The interrupt's resume type and how an answer maps to it (§3.5). */
    Shape shapeOf(String path, Object payload) {
        Optional<Node<?, ?>> node = compatibility.interruptNode(path);
        Class<?> type = node.map(n -> (Class<?>) org.springframework.core.ResolvableType
                .forType(n.getOutputType().getType()).resolve()).orElse(null);
        if (type == boolean.class || type == Boolean.class) {
            return new Shape("boolean", Boolean.class);
        }
        if (type == Hitl.Decision.class) {
            return new Shape("decision", type);
        }
        if (type == RuleApproval.class) {
            return new Shape(RULE_APPROVAL, RuleApproval.class); // SCU-S-06: the rule's desk, asked about the draft
        }
        if (type != null && payload != null && type.isInstance(payload)) {
            return new Shape("same", type);
        }
        return new Shape("value", type);
    }

    /** The interrupts matching a template that a trusted writer wrote; the others are counted as forged. */
    List<AgentInterrupt> trusted(Template<AgentInterrupt> template) {
        List<AgentInterrupt> believed = new java.util.ArrayList<>();
        for (Space.Entry<AgentInterrupt> entry : interrupts.readAllEntries(template, 16)) {
            if (writers.test(entry.issuer())) {
                believed.add(entry.value());
            } else {
                forged.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "ignored an interrupt of run " + entry.value().runId()
                        + " written by " + entry.issuer() + ", which does not serve '" + serving.name() + "'");
            }
        }
        return believed;
    }

    /** The shape of a remote run's question, by its answer type's name. */
    static Shape remoteShape(String answerType) {
        if (answerType.equals(Boolean.class.getName()) || answerType.equals("boolean")) {
            return new Shape("boolean", Boolean.class);
        }
        if (answerType.equals(Hitl.Decision.class.getName())) {
            return new Shape("decision", Hitl.Decision.class);
        }
        if (answerType.equals(RuleApproval.class.getName())) {
            return new Shape(RULE_APPROVAL, RuleApproval.class);
        }
        return new Shape("value", null);
    }

    /** Withdraws a cancelled run's ask from every channel of its desk (SAA-A-06). */
    void cancelAsk(AgentInterrupt interrupt) {
        if (interrupt.askId().isEmpty()) {
            return;
        }
        group.discovery().find(AssetCard.class, c -> c.id().equals(interrupt.desk())).stream().findFirst()
                .ifPresent(card -> deskSpaceOf(interrupt).ifPresent(space ->
                        HitlClient.cancel(space, card, interrupt.askId(), Duration.ofSeconds(30))
                                .exceptionally(failure -> null)));
    }

    // ---------------------------------------------------------------- decisions

    /**
     * Starts watching the desk's space for decisions, and sweeps once now and then for ones it missed. Every replica
     * sweeps, also one whose serving names no desk: a rule names its desk per run (SCU-S-06), and the replica that
     * asked may have left or died before the person decided (found by the model desk, srad/springai-callback-updates.md
     * §10.11).
     */
    void start(java.util.function.BooleanSupplier active) {
        this.active = active;
        sweeper = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofVirtual()
                .name("interrupt-decisions-" + serving.name()).unstarted(r));
        sweeper.scheduleWithFixedDelay(this::sweep, 0, SWEEP.toMillis(), TimeUnit.MILLISECONDS);
        // a replica that is already up sees a new interrupt when it is written, not at its next sweep: it then
        // watches the desk's space and hears the decision at once (§10.11; measured by the model desk demo)
        // (it only subscribes here: a sweep would take the interrupt and write it back, which fires this again)
        newInterrupts = interrupts.notify(waiting(), (SpaceEvent<AgentInterrupt> event) -> {
            if (event.kind() == SpaceEvent.Kind.WRITTEN && !event.entry().askId().isEmpty()) {
                deskSpaceOf(event.entry()).ifPresent(this::watch);
            }
        }, Lease.of(Duration.ofDays(365)));
    }

    /** Subscribes to a space decisions are written in, the first time an open interrupt names it. */
    private void watch(Space deskSpace) {
        decisions.computeIfAbsent(deskSpace, space -> space.notify(Template.of(AssetInvocationResult.class),
                            (SpaceEvent<AssetInvocationResult> event) -> {
                                if (event.kind() == SpaceEvent.Kind.WRITTEN) {
                                    String id = event.entry().invocationId();
                                    ScheduledExecutorService s = sweeper;
                                    if (s != null && !s.isShutdown()) {
                                        s.execute(() -> decide(id));
                                    } else {
                                        Thread.ofVirtual().start(() -> decide(id));
                                    }
                                }
                            }, Lease.of(Duration.ofDays(365))));
    }

    /** Looks at every waiting interrupt of this serving. */
    void sweep() {
        try {
            for (Space.Entry<AgentInterrupt> entry : interrupts.readAllEntries(waiting(), 10_000)) {
                AgentInterrupt interrupt = entry.value();
                if (!interrupt.askId().isEmpty() && writers.test(entry.issuer())) {
                    deskSpaceOf(interrupt).ifPresent(this::watch);
                    decide(interrupt.askId());
                }
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, serving.name() + ": decision sweep failed", e);
        }
    }

    /**
     * Turns the desk's decision on one ask into an {@link AgentResume}, once: the replica that takes the waiting
     * interrupt does it, and writes it back decided.
     */
    void decide(String askId) {
        if (!active.getAsBoolean()) {
            close(); // the serving stopped: another replica, or a later serving, decides
            return;
        }
        // Only an interrupt a replica of this serving wrote is decided: a member cannot forge one naming itself
        // the desk's issuer (SAA-H-02).
        List<AgentInterrupt> believed = trusted(waiting().where("askId", Matchers.eq(askId)));
        // Wait briefly: another check of the same ask (a forged result's) may hold the interrupt for a moment.
        Optional<TakenEntry<AgentInterrupt>> taken = believed.isEmpty() ? Optional.empty()
                : interrupts.take(waiting().where("askId", Matchers.eq(askId)), Lease.of(Duration.ofSeconds(30)),
                        Duration.ofSeconds(2));
        if (taken.isEmpty()) {
            return;
        }
        AgentInterrupt interrupt = taken.get().entry();
        if (!believed.contains(interrupt)) {
            interrupts.complete(taken.get()); // a forged copy beside the real one: removed, never decided
            forged.incrementAndGet();
            LOG.log(System.Logger.Level.WARNING, interrupt.runId() + ": removed an interrupt for ask " + askId
                    + " that no replica of '" + serving.name() + "' wrote");
            return;
        }
        // a decided interrupt waits for its resume; one the desk could not answer waits for a caller or operator
        Lease keep = Lease.of(Duration.ofHours(1));
        Map<String, String> runTag = Map.of(SpaceCheckpointStore.RUN_TAG, interrupt.runId());
        Optional<Space> deskSpace = deskSpaceOf(interrupt);
        if (deskSpace.isEmpty()) {
            interrupts.complete(taken.get(), interrupt, keepFor(interrupt, keep), runTag);
            return;
        }
        String role = ai.badmonkey.agentspaces.constraints.Constraint.roleOf(interrupt.desk());
        List<Space.Issued<AssetInvocationResult>> results = deskSpace.get().readAllIssued(
                Template.of(AssetInvocationResult.class).where("invocationId", Matchers.eq(askId)), 16);
        Optional<Hitl.Decision> decision = Optional.empty();
        for (Space.Issued<AssetInvocationResult> result : results) {
            boolean decider = role.isEmpty() ? result.issuer().peer().value().equals(interrupt.deskIssuer())
                    : holds(result.issuer(), role); // §10.16, SCU-S-12: a holder of the role, by the group's warrants
            if (decider) {
                decision = Optional.of(Hitl.Decision.of(result.entry()));
            } else {
                forged.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, interrupt.runId() + ": ignored a decision on ask " + askId
                        + " written by " + result.issuer() + (role.isEmpty() ? ", not the desk's issuer "
                        + interrupt.deskIssuer() : ", who does not hold role " + role));
            }
        }
        if (decision.isEmpty()) {
            interrupts.complete(taken.get(), interrupt, keepFor(interrupt, keep), runTag);
            return;
        }
        Answer answer = answer(interrupt, decision.get());
        if (answer.failure() != null) {
            if (answer.keepWaiting()) {
                refused.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, interrupt.runId() + ": " + answer.failure()
                        + "; the run keeps waiting for an answer");
                interrupts.complete(taken.get(), interrupt.decided(), Lease.of(interruptedLease), runTag);
                return;
            }
            interrupts.complete(taken.get(), interrupt.decided(), keep, runTag);
            servingSpace.write(new AgentResume(interrupt.runId(), serving.name(), null, askId),
                    Lease.of(Duration.ofMinutes(10)), Map.of(FAILURE_TAG, answer.failure()));
            return;
        }
        interrupts.complete(taken.get(), interrupt.decided(), keep, runTag);
        servingSpace.write(new AgentResume(interrupt.runId(), serving.name(), answer.valueJson(), askId),
                Lease.of(Duration.ofMinutes(10)));
        LOG.log(System.Logger.Level.INFO, interrupt.runId() + ": desk decided '" + decision.get().verdict()
                + "'; resuming");
    }

    /** A resume that ends the run with {@link AgentFailed} carries the reason under this tag. */
    static final String FAILURE_TAG = "aspace.resume-failure";

    /** A decision as a resume value, a run-ending failure, or a refusal that leaves the run waiting. */
    record Answer(String valueJson, String failure, boolean keepWaiting) {
    }

    /** The table of §3.5 (SAA-H-06). */
    static Answer answer(AgentInterrupt interrupt, Hitl.Decision decision) {
        String by = decision.by().isEmpty() ? interrupt.desk() : String.join(", ", decision.by());
        if ("refused".equals(decision.verdict())) {
            return new Answer(null, "the desk refused the ask: " + decision.error() + " " + decision.reason(), false);
        }
        if (Hitl.EXPIRED.equals(decision.verdict()) || Hitl.CANCELLED.equals(decision.verdict())) {
            return new Answer(null, "the desk's ask " + decision.verdict() + " without an answer", false);
        }
        switch (interrupt.shape()) {
            case "decision" -> {
                return new Answer(json(decision), null, false);
            }
            case RULE_APPROVAL -> {
                // the approval id is the ask's: the entry carries it, and the rule gate reads this decision by it
                if (decision.approves()) {
                    // an edit binds the approval to the edited draft: the run settles the edited fields (SCU-S-13)
                    return new Answer(json(new RuleApproval(interrupt.askId(), true, by, decision.reason(),
                            edits(decision.amendedArguments()))), null, false);
                }
                return interrupt.onReject().equals("resume")
                        ? new Answer(json(new RuleApproval(interrupt.askId(), false, by, decision.reason())), null, false)
                        : new Answer(null, "rejected by " + by + ": " + decision.reason(), false);
            }
            case "boolean" -> {
                if (decision.approves()) {
                    return new Answer("true", null, false);
                }
                return interrupt.onReject().equals("resume") ? new Answer("false", null, false)
                        : new Answer(null, "rejected by " + by + ": " + decision.reason(), false);
            }
            default -> {
                if (!decision.approves()) {
                    return new Answer(null, "rejected by " + by + ": " + decision.reason(), false);
                }
                String amended = decision.amendedArguments();
                if (amended != null && !amended.isBlank()) {
                    return decodes(interrupt, amended) ? new Answer(amended, null, false)
                            : new Answer(null, "the desk's amended value does not decode to "
                                    + interrupt.answerType(), true);
                }
                if (interrupt.shape().equals("same")) {
                    return new Answer(interrupt.payloadJson(), null, false);
                }
                return new Answer(null, "the desk approved without the value the run needs (a "
                        + (interrupt.answerType().isEmpty() ? "value" : interrupt.answerType()) + ")", true);
            }
        }
    }

    // ---------------------------------------------------------------- answers

    /**
     * An answer decoded to the interrupt's resume type.
     *
     * @throws IllegalArgumentException naming the type when it does not decode
     */
    static Object decode(AgentInterrupt interrupt, String valueJson, ClassLoader loader) {
        try {
            if (interrupt.answerType().isEmpty()) {
                JsonNode tree = JSON.readTree(valueJson);
                return JSON.treeToValue(tree, Object.class);
            }
            Class<?> type = Class.forName(interrupt.answerType(), false, loader);
            Object value = STRICT.readValue(valueJson, type);
            if (value == null) {
                throw new IllegalArgumentException("null is not a " + interrupt.answerType());
            }
            return value;
        } catch (JacksonException | ClassNotFoundException e) {
            throw new IllegalArgumentException("the answer does not decode to " + interrupt.answerType() + ": "
                    + e.getMessage(), e);
        }
    }

    private static boolean decodes(AgentInterrupt interrupt, String json) {
        try {
            decode(interrupt, json, InterruptBridge.class.getClassLoader());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JacksonException e) {
            return JSON.writeValueAsString(String.valueOf(value));
        }
    }

    // ---------------------------------------------------------------- internals

    private Template<AgentInterrupt> waiting() {
        return Template.of(AgentInterrupt.class).where("agent", Matchers.eq(serving.name()))
                .where("state", Matchers.eq(AgentInterrupt.WAITING));
    }

    /** The rules' space, where role holders write their decisions (§10.16, D13); empty when this peer has no gate. */
    private Optional<Space> rulesSpace() {
        ai.badmonkey.agentspaces.constraints.ConstraintGate gate = group.binder().constraintGate();
        return gate == null ? Optional.empty() : Optional.ofNullable(gate.space());
    }

    /** Whether an agent holds a role now, by the group's warrants as the rule gate reads them (§10.16, SCU-R-10). */
    private boolean holds(ai.badmonkey.agentspaces.common.id.AgentId agent, String role) {
        ai.badmonkey.agentspaces.constraints.ConstraintGate gate = group.binder().constraintGate();
        return gate != null && gate.rolesOf(agent).map(held -> held.contains(role)).orElse(false);
    }

    /**
     * How long a waiting interrupt is written back for: a role's question keeps the wait it was asked with (a person
     * may take days), a desk's the hour the desk path always used.
     */
    private Lease keepFor(AgentInterrupt interrupt, Lease keep) {
        if (!ai.badmonkey.agentspaces.constraints.Constraint.namesRole(interrupt.desk())) {
            return keep;
        }
        Duration wait = serving.interruptWithin() == null ? interruptedLease : serving.interruptWithin();
        Duration left = Duration.between(Instant.now(), interrupt.asked().plus(wait).plus(GRACE));
        return Lease.of(left.isNegative() || left.isZero() ? GRACE : left);
    }

    /** The fields a decision's edit changed, from its {@code amendedArguments}; empty when none. */
    @SuppressWarnings("unchecked")
    static java.util.Map<String, Object> edits(String amendedArguments) {
        if (amendedArguments == null || amendedArguments.isBlank()) {
            return java.util.Map.of();
        }
        try {
            return JSON.readValue(amendedArguments, java.util.LinkedHashMap.class);
        } catch (JacksonException e) {
            return java.util.Map.of();
        }
    }

    private Optional<Space> deskSpaceOf(AgentInterrupt interrupt) {
        if (ai.badmonkey.agentspaces.constraints.Constraint.namesRole(interrupt.desk())) {
            return rulesSpace();
        }
        return group.discovery().find(AssetCard.class, c -> c.id().equals(interrupt.desk())).stream().findFirst()
                .flatMap(card -> {
                    try {
                        return Optional.of(group.space(Hitl.spaceOf(card)));
                    } catch (IllegalArgumentException e) {
                        return Optional.empty();
                    }
                });
    }

    private GroupAdvertisement.MembershipPolicy membershipPolicy() {
        try {
            return group.runtime().advertisement().membershipPolicy();
        } catch (RuntimeException e) {
            return GroupAdvertisement.MembershipPolicy.OPEN;
        }
    }

    private Tagged<AgentFailed> failed(String runId, Map<String, String> replyTags, String reason) {
        LOG.log(System.Logger.Level.WARNING, runId + ": answered with AgentFailed: " + reason);
        return Tagged.of(new AgentFailed(runId, serving.name(), reason), replyTags);
    }

    static Lease resultLease() {
        return RESULT_LEASE;
    }

    @Override
    public void close() {
        decisions.values().forEach(Subscription::close);
        decisions.clear();
        Subscription n = newInterrupts;
        if (n != null) {
            n.close();
        }
        ScheduledExecutorService e = sweeper;
        if (e != null) {
            e.shutdownNow();
        }
    }
}
