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

import ai.badmonkey.agentspaces.agent.remote.Correlation;
import ai.badmonkey.agentspaces.api.entry.EntryId;
import ai.badmonkey.agentspaces.api.entry.LeaseKind;
import ai.badmonkey.agentspaces.api.space.EntryHandle;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.SpaceEvent;
import ai.badmonkey.agentspaces.api.space.Subscription;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.common.time.ChangeSignal;
import ai.badmonkey.agentspaces.common.time.TimeSource;
import ai.badmonkey.agentspaces.common.time.Waits;
import org.springframework.ai.agent.AbstractAgent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.InteractionRequiredException;
import org.springframework.core.ParameterizedTypeReference;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * A Spring AI Agent {@code Agent<I, O>} whose work is a card action on the fleet (srad/agentspaces-springai-agent.md
 * §3.1, SAA-C-01 to C-08). It writes the input entry where the advertising agent takes it and awaits the result, so a
 * {@code GraphAgent} node, a {@code parallel} branch or a tool ({@code AgentTools.asToolCallback}) reaches any card in
 * the group, served in any language, by capability.
 *
 * <p><b>Resolution.</b> The action is resolved against the live cards at each call, so a card that ages out stops
 * being callable and a new replica becomes callable with no rebuild; with no live card the call fails naming the
 * action and its types.
 *
 * <p><b>Correlation</b> (§3.3). The input carries {@value #REPLY_TAG}{@code =<uuid>} and
 * {@value #CORRELATION_TAG}{@code =<runId>/<path>/<attempt>}. A result that carries a reply tag answers this call
 * only when the tag is this call's; a result with no reply tag (a worker that does not copy tags) is matched by the
 * fallback {@link Correlation}, shared record fields by default, as the core's remote actions match today.
 *
 * <p><b>Failure and cancel.</b> A crashed worker needs nothing from the caller: its take lease lapses and the entry
 * is offered again. On a timeout the input is taken back when no worker holds it, and the call fails with a
 * {@link FleetCallException}. When the run is cancelled, or the call loses a {@code SelectionPolicy} race, Spring AI
 * Agent interrupts the thread: the unclaimed input is taken back, the interrupt flag is kept, and the call ends as a
 * cancellation. A claimed input runs to completion and its result lapses unread (SAA-C-04).
 *
 * <p><b>Experimental</b>, as Spring AI Agent is.
 *
 * @param <I> the input entry type
 * @param <O> the output entry type
 */
public final class FleetAgent<I, O> extends AbstractAgent<I, O> {

    /** The tag that addresses a result to one call. */
    public static final String REPLY_TAG = ai.badmonkey.agentspaces.agent.remote.RemoteActions.REPLY_TAG;
    /** The tag that names a call's run, step and attempt, so a worker can recognise a repeat after resume. */
    public static final String CORRELATION_TAG = ai.badmonkey.agentspaces.agent.remote.RemoteActions.CORRELATION_TAG;
    /**
     * The hash of a call's input, which its result carries back, so a step run again reuses a result only for the same
     * input (srad/springai-callback-updates.md SCU-S-10, review finding 6).
     */
    public static final String INPUT_TAG = ai.badmonkey.agentspaces.agent.remote.RemoteActions.INPUT_TAG;
    /** Which start of a served run is under way: 1, then one more per resume; set by {@link FleetAgentServer}. */
    public static final org.springframework.ai.agent.AttributeKey<Integer> ATTEMPT =
            org.springframework.ai.agent.AttributeKey.of(FleetAgent.class.getName() + ".attempt", Integer.class);

    private static final Duration MAX_BACKOFF = Duration.ofSeconds(2);

    private final String actionName;
    private final Class<I> inputType;
    private final Class<O> outputType;
    private final Supplier<Optional<FleetTarget>> resolver;
    private final Duration timeout;
    private final Lease writeLease;
    private final Correlation fallback;
    private final String session;
    private final String callerPeer;

    FleetAgent(String actionName, String description, Class<I> inputType, Class<O> outputType,
               Supplier<Optional<FleetTarget>> resolver, Duration timeout, Lease writeLease, Correlation fallback) {
        this(actionName, description, inputType, outputType, resolver, timeout, writeLease, fallback, null, "");
    }

    FleetAgent(String actionName, String description, Class<I> inputType, Class<O> outputType,
               Supplier<Optional<FleetTarget>> resolver, Duration timeout, Lease writeLease, Correlation fallback,
               String session, String callerPeer) {
        super(actionName, description, ParameterizedTypeReference.forType(inputType),
                ParameterizedTypeReference.forType(outputType), Map.of(), ExecutionPipeline.builder().build());
        this.actionName = Objects.requireNonNull(actionName, "actionName");
        this.inputType = Objects.requireNonNull(inputType, "inputType");
        this.outputType = Objects.requireNonNull(outputType, "outputType");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.writeLease = Objects.requireNonNull(writeLease, "writeLease");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.session = session;
        this.callerPeer = callerPeer == null ? "" : callerPeer;
    }

    /**
     * The tag naming the peer that called: a served run takes cancels and answers only from it or from the serving's
     * own replicas. The caller chooses it and signs it with the input, so naming another peer only lets that peer
     * cancel the caller's own run.
     */
    public static final String CALLER_PEER_TAG = "aspace.caller-peer";

    /** The tag that names the conversation a call belongs to; a served agent with {@code session=entry} keeps it. */
    public static final String SESSION_TAG = "aspace.session";

    /**
     * This agent calling within one conversation (srad/agentspaces-springai-agent.md SAA-M-04): each call carries an
     * {@code aspace.session} tag, so a served agent with session memory answers it with the conversation so far, on
     * whichever replica takes it. Without it, every call is a conversation of its own.
     *
     * @param sessionId the conversation
     * @return a fleet agent whose calls carry the session
     */
    public FleetAgent<I, O> inSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        return new FleetAgent<>(actionName, getDescription(), inputType, outputType, resolver, timeout, writeLease,
                fallback, sessionId, callerPeer);
    }

    /** The action this agent calls. */
    public String actionName() {
        return actionName;
    }

    /** How long one call waits for its result. */
    public Duration timeout() {
        return timeout;
    }

    @Override
    protected O execute(I input, ExecutionContext context) {
        FleetTarget target = resolver.get().orElseThrow(() -> {
            publish(context, FleetCallEvent.Kind.FAILED, "", "", "no live card");
            return new FleetCallException("no live card offers the action '" + actionName + "' taking a "
                    + inputType.getName() + " and returning a " + outputType.getName());
        });
        Object resumeValue = context.consumeResumeValue(ParameterizedTypeReference.forType(Object.class));
        // Inside a served run, the run's take stays held while the fleet does the work: waiting here is progress
        // elsewhere, and a lapse would make another replica call the action again.
        try (FleetLeaseFeature.Keepalive ignored = FleetLeaseFeature.keepalive(
                context.getAttribute(FleetLeaseFeature.TAKE), null)) {
            if (resumeValue != null) {
                Optional<O> answered = answerRemote(target, resumeValue, context);
                if (answered.isPresent()) {
                    return answered.get();
                }
            }
            return call(target, input, context);
        }
    }

    private O call(FleetTarget target, I input, ExecutionContext context) {
        if (!inputType.isInstance(input)) {
            throw new FleetCallException("input must be a " + inputType.getName() + ": "
                    + (input == null ? "null" : input.getClass().getName()));
        }
        String reply = UUID.randomUUID().toString();
        Map<String, String> tags = new LinkedHashMap<>(target.addressTags());
        tags.put(REPLY_TAG, reply);
        if (!callerPeer.isEmpty()) {
            tags.put(CALLER_PEER_TAG, callerPeer);
        }
        tags.put(CORRELATION_TAG, correlationKey(context));
        String inputHash = inputHash(input);
        tags.put(INPUT_TAG, inputHash);
        if (session != null) {
            tags.put(SESSION_TAG, session);
        }
        Integer attempt = context.getAttribute(ATTEMPT);
        if (attempt != null && attempt > 1) {
            // SCU-S-10: a step run again after a resume (a whole parallel node re-runs) pays only for calls that never
            // finished: an earlier attempt's result is used, and its input still pending is awaited, not written again
            Optional<O> earlier = earlierResult(target, context, inputHash);
            if (earlier.isPresent()) {
                publish(context, FleetCallEvent.Kind.REUSED, target.agent(), "", "result of an earlier attempt");
                return earlier.get();
            }
            Optional<String> pending = earlierReply(target, context, input, inputHash);
            if (pending.isPresent()) {
                tags.put(REPLY_TAG, pending.get());
                publish(context, FleetCallEvent.Kind.REUSED, target.agent(), "", "input of an earlier attempt, still pending");
                // no input for the fallback correlation: only a result under that attempt's reply tag answers it
                return await(target, null, null, tags, pending.get(), context);
            }
        }
        return await(target, input, input, tags, reply, context);
    }

    /** The SHA-256 of the input's JSON, hex: what {@link #INPUT_TAG} carries. */
    static String inputHash(Object input) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(InterruptBridge.json(input).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code <runId>/<path>/}: what every attempt of this step's call shares. */
    private static String stepOf(ExecutionContext context) {
        return context.getRunId().runId() + "/" + context.getPath() + "/";
    }

    /**
     * A result an earlier attempt of this step received for the same input, written by a peer serving the agent
     * (SCU-S-10). With no known serving peer nothing is reused: a result any member could have written is not trusted.
     */
    private Optional<O> earlierResult(FleetTarget target, ExecutionContext context, String inputHash) {
        String step = stepOf(context);
        String now = correlationKey(context);
        if (target.issuerPeers().isEmpty()) {
            return Optional.empty();
        }
        try {
            for (Space.Entry<O> entry : target.resultSpace().readAllEntries(Template.of(outputType), 1_000)) {
                Map<String, String> t = entry.tags() == null ? Map.of() : entry.tags();
                String key = t.getOrDefault(CORRELATION_TAG, "");
                if (key.startsWith(step) && !key.equals(now) && inputHash.equals(t.get(INPUT_TAG))
                        && entry.issuer() != null && target.issuerPeers().contains(entry.issuer().peer().value())) {
                    return Optional.of(entry.value());
                }
            }
        } catch (UnsupportedOperationException e) {
            // a space without entry reads: call again
        }
        return Optional.empty();
    }

    /** The reply tag of an earlier attempt's input still in the task space, offered or held (SCU-S-10). */
    private Optional<String> earlierReply(FleetTarget target, ExecutionContext context, I input, String inputHash) {
        String step = stepOf(context);
        try {
            for (Space.Entry<?> entry : target.taskSpace().readAllEntries(Template.of(target.inputType()), 1_000)) {
                Map<String, String> t = entry.tags();
                if (t != null && t.getOrDefault(CORRELATION_TAG, "").startsWith(step) && t.containsKey(REPLY_TAG)
                        && (inputHash.equals(t.get(INPUT_TAG)) || java.util.Objects.equals(entry.value(), input))) {
                    return Optional.of(t.get(REPLY_TAG));
                }
            }
        } catch (UnsupportedOperationException e) {
            // a space without entry reads: write again
        }
        return Optional.empty();
    }

    /**
     * Answers a remote run this call left waiting (SAA-C-07): when the caller's run resumes with a value, this step
     * runs again, finds the {@link AgentInterrupted} its earlier call received, and sends the value as that run's
     * {@link AgentResume}, waiting for the run's result as for any call.
     */
    private Optional<O> answerRemote(FleetTarget target, Object value, ExecutionContext context) {
        String step = context.getRunId().runId() + "/" + context.getPath() + "/";
        Optional<AgentInterrupted> waiting = Optional.empty();
        try {
            waiting = target.resultSpace().readAllEntries(Template.of(AgentInterrupted.class), 1_000).stream()
                    .filter(e -> e.tags() != null && e.tags().getOrDefault(CORRELATION_TAG, "").startsWith(step))
                    .map(Space.Entry::value).reduce((first, second) -> second);
        } catch (UnsupportedOperationException e) {
            return Optional.empty();
        }
        if (waiting.isEmpty()) {
            return Optional.empty();
        }
        AgentInterrupted remote = waiting.get();
        String reply = UUID.randomUUID().toString();
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put(REPLY_TAG, reply);
        tags.put(CORRELATION_TAG, correlationKey(context));
        if (session != null) {
            tags.put(SESSION_TAG, session);
        }
        publish(context, FleetCallEvent.Kind.RESUMED, target.agent(), remote.runId(), "");
        return Optional.of(await(target, new AgentResume(remote.runId(), remote.agent(),
                InterruptBridge.json(value), remote.questionId()), null, tags, reply, context));
    }

    /** Writes an entry (an input, or a resume) and waits for the result that answers it. */
    private O await(FleetTarget target, Object toWrite, I input, Map<String, String> tags, String reply,
                    ExecutionContext context) {
        Template<O> results = Template.of(outputType);
        // awaiting an earlier attempt's input (SCU-S-10), its result may already be here: the reply tag alone names it
        Set<EntryId> before = toWrite == null ? Set.of() : entryIds(target.resultSpace(), results);
        AtomicReference<O> answer = new AtomicReference<>();
        AtomicReference<AgentFailed> failure = new AtomicReference<>();
        ChangeSignal arrived = new ChangeSignal(TimeSource.system());
        // Subscribe before the write, so no result can slip between the write and the watch.
        Subscription subscription = target.resultSpace().notify(results, (SpaceEvent<O> event) -> {
            if (event.kind() == SpaceEvent.Kind.WRITTEN && !before.contains(event.entryId())
                    && answers(target, input, reply, event.tags(), event.issuer(), event.entry())) {
                answer.compareAndSet(null, event.entry());
                arrived.run();
            }
        }, Lease.of(timeout.plusMinutes(1)));
        // A served agent that cannot answer says why, under this call's reply tag (SAA-S-06).
        Subscription failures = target.resultSpace().notify(Template.of(AgentFailed.class)
                .whereTag(REPLY_TAG, Matchers.eq(reply)), (SpaceEvent<AgentFailed> event) -> {
            if (event.kind() == SpaceEvent.Kind.WRITTEN) {
                failure.compareAndSet(null, event.entry());
                arrived.run();
            }
        }, Lease.of(timeout.plusMinutes(1)));
        // A worker whose result the rule gate refused answers Refused under this call's reply tag (§10.12).
        AtomicReference<ai.badmonkey.agentspaces.agent.remote.Refused> refusal = new AtomicReference<>();
        Subscription refusals = target.resultSpace().notify(Template.of(ai.badmonkey.agentspaces.agent.remote.Refused.class)
                .whereTag(REPLY_TAG, Matchers.eq(reply)), (SpaceEvent<ai.badmonkey.agentspaces.agent.remote.Refused> event) -> {
            if (event.kind() == SpaceEvent.Kind.WRITTEN) {
                refusal.compareAndSet(null, event.entry());
                arrived.run();
            }
        }, Lease.of(timeout.plusMinutes(1)));
        // A served run that stops for an answer says so under this call's reply tag (SAA-C-07).
        AtomicReference<AgentInterrupted> waiting = new AtomicReference<>();
        Subscription interrupts = target.resultSpace().notify(Template.of(AgentInterrupted.class)
                .whereTag(REPLY_TAG, Matchers.eq(reply)), (SpaceEvent<AgentInterrupted> event) -> {
            if (event.kind() == SpaceEvent.Kind.WRITTEN) {
                waiting.compareAndSet(null, event.entry());
                arrived.run();
            }
        }, Lease.of(timeout.plusMinutes(1)));
        EntryHandle written = null;
        try {
            String entryId;
            if (toWrite != null) {
                written = target.taskSpace().write(toWrite, writeLease, tags);
                entryId = written.entryId().toString();
                publish(context, FleetCallEvent.Kind.WRITTEN, target.agent(), entryId, "");
            } else {
                entryId = ""; // awaiting an earlier attempt's input (SCU-S-10): nothing written here
            }
            long deadline = TimeSource.system().monoNanos() + timeout.toNanos();
            long backoffMillis = 100;
            boolean deskWait = false;
            LeaseKind lastSeen = LeaseKind.WRITE;
            while (TimeSource.system().monoNanos() < deadline) {
                long seen = arrived.seen();
                O found = answer.get();
                if (found == null) {
                    found = backstop(target, results, before, input, reply);
                }
                if (found != null) {
                    publish(context, FleetCallEvent.Kind.COMPLETED, target.agent(), entryId, "");
                    return found;
                }
                AgentFailed failed = failure.get();
                if (failed == null) {
                    failed = failedBackstop(target, reply);
                }
                if (failed != null) {
                    publish(context, FleetCallEvent.Kind.FAILED, target.agent(), entryId, failed.reason());
                    throw new FleetCallException("'" + target.agent() + "' could not answer entry " + entryId
                            + " (run " + failed.runId() + "): " + failed.reason());
                }
                ai.badmonkey.agentspaces.agent.remote.Refused refused = refusal.get();
                if (refused == null) {
                    refused = refusedBackstop(target, reply);
                }
                if (refused != null) {
                    publish(context, FleetCallEvent.Kind.FAILED, target.agent(), entryId, "refused: " + refused.kind());
                    throw new FleetRefusedException(target.agent(), entryId, refused);
                }
                AgentInterrupted asked = waiting.get();
                if (asked == null) {
                    asked = interruptedBackstop(target, reply);
                }
                if (asked != null && ("desk".equals(asked.answerFrom())
                        || ai.badmonkey.agentspaces.constraints.Constraint.namesRole(asked.answerFrom()))) {
                    // Only the desk, or a holder of the rule's role (srad/springai-callback-updates.md §10.16), may
                    // answer: the call keeps waiting for the run's result, as an A2A task stays working (§3.10); the
                    // decision resumes the run and its result arrives here.
                    if (!deskWait) {
                        publish(context, FleetCallEvent.Kind.INTERRUPTED, target.agent(), entryId,
                                "waiting for approval at " + asked.desk() + ": " + asked.question());
                        deskWait = true;
                    }
                } else if (asked != null) {
                    publish(context, FleetCallEvent.Kind.INTERRUPTED, target.agent(), entryId, asked.question());
                    // The caller's run stops here too; resuming it with a value answers the remote run.
                    throw new InteractionRequiredException(asked, context.getRunId(), context.getPath());
                }
                LeaseKind now = holdOf(target, reply);
                if (now != lastSeen) {
                    publish(context, now == LeaseKind.TAKE ? FleetCallEvent.Kind.CLAIMED : FleetCallEvent.Kind.REOFFERED,
                            target.agent(), entryId, "");
                    lastSeen = now;
                }
                long remainingMillis = Math.max(1, (deadline - TimeSource.system().monoNanos()) / 1_000_000);
                arrived.await(seen, Waits.deadline(arrived.time(),
                        Duration.ofMillis(Math.min(backoffMillis, remainingMillis))));
                backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF.toMillis());
            }
            O last = answer.get();
            if (last != null) {
                publish(context, FleetCallEvent.Kind.COMPLETED, target.agent(), entryId, "");
                return last;
            }
            publish(context, FleetCallEvent.Kind.TIMED_OUT, target.agent(), entryId, timeout.toString());
            if (written != null) {
                withdrawIfOffered(target, written, reply, context, entryId);
            }
            throw new FleetCallException("no " + outputType.getSimpleName() + " from '" + target.agent()
                    + "' for entry " + entryId + " within " + timeout + " (action '" + actionName + "')");
        } catch (InterruptedException e) {
            if (written != null) {
                if (!withdrawIfOffered(target, written, reply, context, written.entryId().toString())) {
                    cancelServedRun(target, written.entryId().toString(), context);
                }
            }
            publish(context, FleetCallEvent.Kind.CANCELLED, target.agent(),
                    written == null ? "" : written.entryId().toString(), "");
            Thread.currentThread().interrupt();
            throw new FleetCallException("fleet call to '" + actionName + "' cancelled", e);
        } finally {
            subscription.close();
            failures.close();
            refusals.close();
            interrupts.close();
        }
    }

    /** The backstop for a served run's interrupt answer, as for results. */
    private static AgentInterrupted interruptedBackstop(FleetTarget target, String reply) {
        try {
            List<? extends Space.Entry<AgentInterrupted>> listed = target.resultSpace().readAllEntries(
                    Template.of(AgentInterrupted.class).whereTag(REPLY_TAG, Matchers.eq(reply)), 1);
            return listed.isEmpty() ? null : listed.get(0).value();
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    /** The backstop for a worker's refusal answer, as for results. */
    private static ai.badmonkey.agentspaces.agent.remote.Refused refusedBackstop(FleetTarget target, String reply) {
        try {
            List<? extends Space.Entry<ai.badmonkey.agentspaces.agent.remote.Refused>> listed = target.resultSpace()
                    .readAllEntries(Template.of(ai.badmonkey.agentspaces.agent.remote.Refused.class)
                            .whereTag(REPLY_TAG, Matchers.eq(reply)), 1);
            return listed.isEmpty() ? null : listed.get(0).value();
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    /** The backstop for a served agent's failure answer, as for results. */
    private static AgentFailed failedBackstop(FleetTarget target, String reply) {
        try {
            List<? extends Space.Entry<AgentFailed>> listed = target.resultSpace().readAllEntries(
                    Template.of(AgentFailed.class).whereTag(REPLY_TAG, Matchers.eq(reply)), 1);
            return listed.isEmpty() ? null : listed.get(0).value();
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    /**
     * Whether a result answers this call: by its reply tag when it carries one. Without one (a worker that copies no
     * tags), only a result written on a peer serving the called agent (any of its replicas) counts, by the fallback
     * correlation: parallel branches that send the same input to other agents would otherwise take their answers.
     */
    private boolean answers(FleetTarget target, I input, String reply, Map<String, String> tags,
                            ai.badmonkey.agentspaces.common.id.AgentId writer, Object candidate) {
        if (!outputType.isInstance(candidate)) {
            return false;
        }
        String tagged = tags == null ? null : tags.get(REPLY_TAG);
        if (tagged != null) {
            return tagged.equals(reply);
        }
        if (writer != null && !target.issuerPeers().isEmpty()
                && !target.issuerPeers().contains(writer.peer().value())) {
            return false; // another agent's answer: a parallel branch asking another agent the same thing
        }
        return input != null && fallback.matches(input, candidate);
    }

    /** The poll backstop: covers a subscription that lapsed mid-wait. */
    private O backstop(FleetTarget target, Template<O> results, Set<EntryId> before, I input, String reply) {
        try {
            for (Space.Entry<O> entry : target.resultSpace().readAllEntries(results, 1_000)) {
                if (!before.contains(entry.entryId())
                        && answers(target, input, reply, entry.tags(), entry.issuer(), entry.value())) {
                    return entry.value();
                }
            }
        } catch (UnsupportedOperationException e) {
            return null; // a space without entry reads: the subscription alone delivers
        }
        return null;
    }

    /** Whether the input is held under a take lease (TAKE), offered (WRITE), or gone from this replica's view (TAKE). */
    private LeaseKind holdOf(FleetTarget target, String reply) {
        try {
            List<? extends Space.Entry<?>> listed = target.taskSpace().readAllEntries(
                    Template.of(target.inputType()).whereTag(REPLY_TAG, Matchers.eq(reply)), 2);
            return listed.isEmpty() ? LeaseKind.TAKE : listed.get(0).lease().kind();
        } catch (UnsupportedOperationException e) {
            return LeaseKind.WRITE;
        }
    }

    /** Takes the input back when no worker holds it; a claimed input is left to its worker (SAA-C-04). */
    private boolean withdrawIfOffered(FleetTarget target, EntryHandle written, String reply,
                                      ExecutionContext context, String entryId) {
        boolean wasInterrupted = Thread.interrupted(); // read the space without the interrupt in the way
        try {
            if (holdOf(target, reply) == LeaseKind.WRITE) {
                written.cancel();
                publish(context, FleetCallEvent.Kind.WITHDRAWN, target.agent(), entryId, "");
                return true;
            }
            return false;
        } catch (RuntimeException e) {
            return false; // best effort: an input left behind lapses with its write lease
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * A served Spring AI Agent that claimed the input runs it as {@code <agent>:<entry id>}: ask it to stop
     * (SAA-C-04), so a cancelled run or a losing branch leaves no remote run, and no desk ask, behind. Other claimed
     * work runs to completion and its result lapses unread.
     */
    private void cancelServedRun(FleetTarget target, String entryId, ExecutionContext context) {
        if (!target.servedAgent()) {
            return;
        }
        boolean wasInterrupted = Thread.interrupted();
        try {
            target.taskSpace().write(new AgentCancel(target.agent() + ":" + entryId, "", target.agent(),
                    "run " + context.getRunId().runId()), Lease.of(Duration.ofMinutes(10)));
        } catch (RuntimeException e) {
            // Best effort: the remote run then finishes and its result lapses unread.
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static Set<EntryId> entryIds(Space space, Template<?> template) {
        Set<EntryId> ids = new HashSet<>();
        try {
            for (Space.Entry<?> entry : space.readAllEntries(template, 1_000)) {
                ids.add(entry.entryId());
            }
        } catch (UnsupportedOperationException e) {
            // A space without entry reads: nothing to exclude.
        }
        return ids;
    }

    /** {@code <runId>/<path>/<attempt>}: a step repeated after a resume keeps its path with the next attempt. */
    private static String correlationKey(ExecutionContext context) {
        Integer attempt = context.getAttribute(ATTEMPT);
        return context.getRunId().runId() + "/" + context.getPath() + "/" + (attempt == null ? 1 : attempt);
    }

    private void publish(ExecutionContext context, FleetCallEvent.Kind kind, String agent, String entryId,
                         String detail) {
        try {
            context.getPipeline().publish(new FleetCallEvent(context.getPath(), kind, actionName, agent, entryId,
                    detail));
        } catch (java.util.concurrent.CancellationException e) {
            Thread.currentThread().interrupt(); // the run was cancelled while publishing; the caller sees it next
        }
    }

    @Override
    public String toString() {
        return "FleetAgent[" + actionName + ": " + inputType.getSimpleName() + " -> " + outputType.getSimpleName()
                + "]";
    }
}
