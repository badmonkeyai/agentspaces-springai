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
import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.agent.Tagged;
import ai.badmonkey.agentspaces.agent.spi.TypedTake;
import ai.badmonkey.agentspaces.agent.spi.TypedTakes;
import ai.badmonkey.agentspaces.api.ad.AgentCard;
import ai.badmonkey.agentspaces.api.ad.CardAction;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.common.id.AgentId;
import ai.badmonkey.agentspaces.common.id.PeerId;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.AgentRunResult;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.Feature;
import org.springframework.ai.agent.InteractionRequiredException;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.RunHook;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.checkpoint.CheckpointFeature;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Serves Spring AI Agent agents on the fleet (srad/agentspaces-springai-agent.md §3.2, §3.3, §3.9, SAA-S-01 to S-09,
 * SAA-K-01 to K-09): each as a crash-safe take worker and a function on its own card, so a fleet agent, a Python or
 * TypeScript client, or a flow can call it. A replica that dies mid-run loses its lease; another takes the task and,
 * from its checkpoint, continues after the last completed step.
 *
 * <p>Per taken entry: the run id is {@code <serving>:<entry id>}, so a re-take on any replica derives the same id,
 * which is what checkpoints key on; the session id is the input's {@code aspace.session} tag, whatever the serving's
 * {@code session} (which only says whether {@code SessionFeature} keeps the turns), or the run id without one. When the
 * run has a checkpoint, this build's compatibility with it is checked first (§3.9): an incompatible build writes an
 * {@link AgentLapse} and lets its take lapse, and the run ends with {@link AgentFailed} after
 * {@code incompatible-attempts} lapses, never restarting from its input. The user's agent runs inside a
 * {@link ServedAgent} carrying {@link FleetLeaseFeature}, {@link CheckpointFeature} over a
 * {@link SpaceCheckpointStore}, and any further features. Outcomes follow the binder's semantics: an output of the
 * serving's type is written with the caller's {@code aspace.reply}, {@code aspace.session} and {@code a2a.task} tags
 * copied (through {@link Tagged}); a failure lets the lease lapse, until {@code max-attempts} failures of the run on
 * this replica, when {@link AgentFailed} answers; an output of another type, or an interrupt (served from phase 6),
 * answers {@link AgentFailed} at once; a {@code null} output completes with nothing written.
 *
 * <p><b>Experimental</b>, as Spring AI Agent is.
 */
public final class FleetAgentServer {

    /** The card meta key naming the framework. */
    public static final String FRAMEWORK = "framework";
    /** Tags an input may carry that its result carries back. */
    public static final List<String> REPLY_TAGS = List.of(FleetAgent.REPLY_TAG, "aspace.session", "a2a.task",
            FleetAgent.CORRELATION_TAG, "a2a.caller", FleetAgent.CALLER_PEER_TAG, FleetAgent.INPUT_TAG);

    private static final System.Logger LOG = System.getLogger(FleetAgentServer.class.getName());
    private static final ThreadLocal<Integer> ATTEMPT = new ThreadLocal<>();

    private final AgentSpaces.GroupContext group;
    private final List<Supplier<Feature>> features = new ArrayList<>();
    private final Failures attempts = new Failures(() -> this.checkpoints.lease());
    private final Failures resumeFailures = new Failures(() -> this.checkpoints.lease());
    /** Loads of a run whose newest checkpoint's body did not arrive (SAA-Q-REL-03), forgotten after a lease. */
    private final Failures loadFailures = new Failures(() -> this.checkpoints.lease());
    private volatile CheckpointSettings checkpoints = CheckpointSettings.defaults();
    private volatile org.springframework.ai.session.SessionService sessions;
    private final List<SpaceCheckpointStore> stores = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.atomic.AtomicLong runs = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong resumes = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong resumesAcrossBuilds = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lapses = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong failedAnswers = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong interrupted = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong answered = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong forgedDecisions = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong refusedAnswers = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lateCheckpoints = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong refusedCancels = new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, Serving<?, ?>> servings = new ConcurrentHashMap<>();
    /** The runs this replica is executing: the thread to interrupt on a cancel, and the A2A task that started each. */
    private final Map<String, Active> active = new ConcurrentHashMap<>();
    private final Map<String, String> cancelledBy = new ConcurrentHashMap<>();

    private record Active(Thread thread, String taskId, String serving, String callerPeer) {
    }
    private volatile ai.badmonkey.agentspaces.connect.hitl.HitlClient.Trust deskTrust =
            ai.badmonkey.agentspaces.connect.hitl.HitlClient.Trust.openCore();

    /** One serving's parts, kept so {@link #serve} can start its resume take and its desk watch. */
    private record Serving<I, O>(ServedAgent<I, O> served, AgentServing serving,
                                 CheckpointCompatibility compatibility, SpaceCheckpointStore store,
                                 InterruptBridge bridge, Space space, ClassLoader loader) {
    }

    /**
     * What this server's served agents have done (SAA-O-03), for meters and operators.
     *
     * @param runs                 runs started, resumes included
     * @param resumes              runs resumed from a checkpoint
     * @param resumesAcrossBuilds  resumes of a checkpoint another build (another fingerprint) wrote
     * @param lapses               takes let lapse because this build could not continue the run
     * @param failedAnswers        runs answered with {@link AgentFailed}
     * @param checkpointWrites     checkpoints written
     * @param checkpointBytes      checkpoint bytes written
     * @param untrustedCheckpoints checkpoints ignored for an untrusted writer
     * @param interrupts           runs that stopped for an answer (SAA-H-01)
     * @param answers              interrupted runs resumed with an answer (SAA-H-03)
     * @param forgedDecisions      desk decisions ignored for a writer other than the desk's issuer (SAA-H-02)
     * @param refusedAnswers       answers refused for not decoding to the interrupt's type; the run keeps waiting
     * @param lateCheckpoints      answers left to lapse because the run's checkpoint had not arrived (SAA-Q-REL-04)
     * @param refusedCancels       cancels ignored for a writer that neither called the run nor serves it
     * @param unavailableCheckpoints loads whose newest checkpoint's body did not arrive within the load wait; each
     *                             let the take lapse (SAA-Q-REL-03)
     */
    public record Stats(long runs, long resumes, long resumesAcrossBuilds, long lapses, long failedAnswers,
                        long checkpointWrites, long checkpointBytes, long untrustedCheckpoints, long interrupts,
                        long answers, long forgedDecisions, long refusedAnswers, long lateCheckpoints,
                        long refusedCancels, long unavailableCheckpoints) {
    }

    /** What {@link #serve} bound, so {@link #leave} and {@link #rejoin} can end and redo it. */
    private record Served(Agent<?, ?> agent, AgentServing serving, AgentBinder.Bound bound, Thread resumer) {
    }

    private final Map<String, Served> served = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong leaves = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong rejoins = new java.util.concurrent.atomic.AtomicLong();

    /**
     * Takes a served agent out of the fleet (srad/springai-callback-updates.md SCU-C-04): stops taking new runs, waits up
     * to {@code drain} for the runs in hand to finish with their takes renewed, then ends the binding and withdraws the
     * agent's card now, so callers stop finding it within a gossip round. A run still going after {@code drain} is
     * interrupted; its take lapses and another replica resumes it from its last checkpoint. The peer stays a member.
     *
     * @param serving the serving's name
     * @param drain   how long the runs in hand may take
     * @return whether every run finished within {@code drain}; false too when nothing by that name is served
     */
    public boolean leave(String serving, java.time.Duration drain) {
        Served s = served.get(serving);
        if (s == null || !s.bound().isRunning()) {
            return false;
        }
        long started = System.nanoTime();
        boolean done = s.bound().drain(drain);
        // a resumed run is the serving's work too: its loop stops taking answers with the binding and is waited for
        // within the same drain (review finding 7)
        if (s.resumer() != null) {
            long left = (drain == null ? 0 : drain.toNanos()) - (System.nanoTime() - started);
            try {
                if (left > 0) {
                    s.resumer().join(java.time.Duration.ofNanos(left));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            done &= !s.resumer().isAlive();
        }
        group.binder().withdraw(s.bound());
        leaves.incrementAndGet();
        LOG.log(System.Logger.Level.INFO, "Spring AI Agent '" + serving + "' left the fleet"
                + (done ? "" : "; runs still going after " + drain + " lapse to another replica"));
        return done;
    }

    /**
     * Serves an agent again after {@link #leave}: binds it as {@link #serve} did, which publishes a newer card that
     * supersedes the withdrawal.
     *
     * @param serving the serving's name
     * @return the new binding
     * @throws IllegalStateException when nothing by that name was served, or it is still serving
     */
    public AgentBinder.Bound rejoin(String serving) {
        Served s = served.get(serving);
        if (s == null) {
            throw new IllegalStateException("no Spring AI Agent '" + serving + "' was served here");
        }
        if (s.bound().isRunning()) {
            throw new IllegalStateException("Spring AI Agent '" + serving + "' is still serving");
        }
        AgentBinder.Bound bound = serve(s.agent(), s.serving());
        rejoins.incrementAndGet();
        return bound;
    }

    /** Whether the serving takes runs now. */
    public boolean isServing(String serving) {
        Served s = served.get(serving);
        return s != null && s.bound().isAccepting();
    }

    /** How many leaves and rejoins this server made (SCU-C-05). */
    public long leaves() {
        return leaves.get();
    }

    public long rejoins() {
        return rejoins.get();
    }

    /** A snapshot of the counters. */
    public Stats stats() {
        return new Stats(runs.get(), resumes.get(), resumesAcrossBuilds.get(), lapses.get(), failedAnswers.get(),
                stores.stream().mapToLong(st -> st.writes.get()).sum(),
                stores.stream().mapToLong(st -> st.bytes.get()).sum(),
                stores.stream().mapToLong(st -> st.untrusted.get()).sum(), interrupted.get(), answered.get(),
                forgedDecisions.get(), refusedAnswers.get(), lateCheckpoints.get(), refusedCancels.get(),
                stores.stream().mapToLong(st -> st.unavailable.get()).sum());
    }

    /**
     * A server binding into one group.
     *
     * @param group the group whose spaces the served agents take from
     */
    public FleetAgentServer(AgentSpaces.GroupContext group) {
        this.group = Objects.requireNonNull(group, "group");
    }

    /**
     * Adds a feature every served agent runs with, beside the lease and checkpoint features; one instance per agent.
     *
     * @param feature makes the feature
     * @return this server
     */
    public FleetAgentServer feature(Supplier<Feature> feature) {
        features.add(Objects.requireNonNull(feature, "feature"));
        return this;
    }

    /**
     * Session memory for agents served from now on (srad/agentspaces-springai-agent.md SAA-M-04): a serving with
     * {@code session=entry} runs Spring AI Agent's {@code SessionFeature} over this service, keyed by the run's session
     * id, so every replica serving the agent reads the same conversation, and a run that fails over between turns
     * keeps it. Needs {@code spring-ai-agent-session} on the classpath.
     *
     * @param service the session service, normally over {@code SpaceSessionRepository}; null for none
     * @return this server
     */
    public FleetAgentServer sessions(org.springframework.ai.session.SessionService service) {
        this.sessions = service;
        return this;
    }

    /**
     * Which desk issuers a {@code #name} interrupt desk may resolve to (SPEC §6.1a, "A desk of people"): pinned issuers, or a platform's
     * proof. The open core's default trusts a {@code #name} only in a group that is not open; a full card id names one
     * issuer's desk always.
     *
     * @param trust the trust
     * @return this server
     */
    public FleetAgentServer deskTrust(ai.badmonkey.agentspaces.connect.hitl.HitlClient.Trust trust) {
        this.deskTrust = Objects.requireNonNull(trust, "trust");
        return this;
    }

    /**
     * Where and how agents served from now on keep checkpoints.
     *
     * @param settings the settings
     * @return this server
     */
    public FleetAgentServer checkpoints(CheckpointSettings settings) {
        this.checkpoints = Objects.requireNonNull(settings, "settings");
        return this;
    }

    /**
     * Serves an agent as a function on its own card.
     *
     * @param agent   the agent
     * @param serving how
     * @return the binding; closing it stops serving
     */
    public <I, O> AgentBinder.Bound serve(Agent<I, O> agent, AgentServing serving) {
        AgentBinder.Bound bound = group.bindTakes(takesFor(agent, serving));
        Serving<?, ?> parts = servings.get(serving.name());
        Thread resumer = null;
        if (parts != null && parts.store() != null) {
            parts.bridge().start(bound::isRunning);
            resumer = Thread.ofVirtual().name("agent-resume-" + serving.name()).start(() -> resumeLoop(parts, bound));
        }
        served.put(serving.name(), new Served(agent, serving, bound, resumer));
        if (parts != null) {
            watchCancels(parts, bound); // a running run is cancelled with or without checkpoints (SAA-A-06, C-04)
        }
        LOG.log(System.Logger.Level.INFO, "serving Spring AI Agent '" + serving.name() + "' ("
                + serving.inputType().getSimpleName() + " -> " + serving.outputType().getSimpleName() + ") in "
                + (serving.space().isEmpty() ? "the group's space" : "'" + serving.space() + "'")
                + (serving.checkpoint() ? ", checkpointing in '" + checkpoints.space() + "'" : ", without checkpoints"));
        return bound;
    }

    /**
     * The typed takes that serve an agent: what {@link #serve} binds, and what a flow's catalogue holds, so a flow
     * manifest can place the agent as a stage (SAA-S-08).
     *
     * @param agent   the agent
     * @param serving how
     * @return the bindable
     */
    public <I, O> TypedTakes takesFor(Agent<I, O> agent, AgentServing serving) {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(serving, "serving");
        String saa = springAiAgentVersion();
        CheckpointCompatibility compatibility = new CheckpointCompatibility(serving.name(), agent, serving.version(),
                serving.compatibleFrom(), saa);
        SpaceCheckpointStore store = null;
        if (serving.checkpoint()) {
            Space space;
            try {
                space = group.space(checkpoints.space());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("serving '" + serving.name() + "' checkpoints into '"
                        + checkpoints.space() + "', which group '" + group.name() + "' has not opened: set"
                        + " agentspaces.springai.agent.checkpoint.space to one of its spaces, or turn checkpoints off"
                        + " for the serving", e);
            }
            store = new SpaceCheckpointStore(space, serving.name(), compatibility.fingerprint(), serving.version(), saa,
                    compatibility::schemaOf, trustedWriters(serving.name()), checkpoints.lease(), checkpoints.maxBytes());
            stores.add(store);
        }
        ExecutionPipeline.Builder pipeline = ExecutionPipeline.builder();
        pipeline.installHook(new AttemptHook());
        new FleetLeaseFeature().install(pipeline);
        new FleetObservationFeature(group.binder()::instrumentation, serving.name()).install(pipeline);
        new FleetRefusalFeature().install(pipeline); // a fleet tool's Refused reaches the model as the tool's result
        if (store != null) {
            new CheckpointFeature(store).install(pipeline);
        }
        if (sessions != null && serving.session().equals("entry")) {
            Sessions.install(pipeline, sessions);
        }
        features.forEach(f -> f.get().install(pipeline));
        ServedAgent<I, O> served = new ServedAgent<>(agent, serving.name(), pipeline.build());
        String description = serving.description().isEmpty() && agent.getDescription() != null
                ? agent.getDescription() : serving.description();
        Space servingSpace = servingSpace(serving);
        InterruptBridge bridge = new InterruptBridge(group, serving, compatibility,
                store == null ? servingSpace : group.space(checkpoints.space()), servingSpace,
                checkpoints.interruptedLease(), deskTrust, forgedDecisions, refusedAnswers)
                .writers(trustedWriters(serving.name()));
        Serving<I, O> parts = new Serving<>(served, serving, compatibility, store, bridge, servingSpace,
                agent.getClass().getClassLoader());
        Serving<?, ?> previous = servings.put(serving.name(), parts);
        if (previous != null) {
            previous.bridge().close();
        }
        TypedTake take = new TypedTake(serving.name(), serving.inputType(), serving.outputType(), serving.space(),
                serving.lease().toString(), "1s", serving.concurrency(), description, CardAction.EMBABEL_ACTION, true,
                List.of(), List.of(), "", (entry, context) -> run(parts, entry, context));
        // One goal, the serving's name: goal planners (Embabel's, through its fleet bridge) plan toward a card's
        // goals, so a served agent with none could be called but never planned toward.
        return new TypedTakes(serving.name(), description, List.of(serving.name()), meta(serving, compatibility),
                List.of(take));
    }

    @SuppressWarnings("unchecked")
    private <I, O> Object run(Serving<I, O> parts, Object entry, TakeContext context) {
        ServedAgent<I, O> served = parts.served();
        AgentServing serving = parts.serving();
        CheckpointCompatibility compatibility = parts.compatibility();
        SpaceCheckpointStore store = parts.store();
        Map<String, String> inputTags = context.taken().tags();
        String runId = serving.name() + ":" + context.entryId();
        String taggedSession = inputTags.get("aspace.session");
        String sessionId = taggedSession != null && !taggedSession.isBlank() ? taggedSession : runId;
        Map<String, String> replyTags = replyTags(inputTags);
        RunIdentification id = new RunIdentification(sessionId, runId);
        int attempt = 1;
        runs.incrementAndGet();
        if (store != null) {
            Optional<AgentCheckpoint> checkpoint;
            try {
                checkpoint = store.load(runId, loadWait(serving));
                loadFailures.remove(runId);
            } catch (CheckpointUnavailableException e) {
                // SAA-Q-REL-03: the run's newest checkpoint has a head but its body has not arrived from any holder
                int failures = loadFailures.add(runId);
                if (failures < serving.maxAttempts()) {
                    LOG.log(System.Logger.Level.WARNING, e.getMessage() + " (attempt " + failures + " of "
                            + serving.maxAttempts() + "); the take lapses so this or another replica loads it again");
                    throw e;
                }
                loadFailures.remove(runId);
                checkpoint = store.giveUp(runId);
                LOG.log(System.Logger.Level.WARNING, runId + ": checkpoint seq " + e.expected() + " never arrived in "
                        + failures + " attempts; " + checkpoint.map(c -> "resuming from seq " + c.seq()
                        + ", the newest readable").orElse("restarting from its input"));
            }
            if (checkpoint.isPresent()) {
                Optional<String> refusal = compatibility.refuse(checkpoint.get());
                if (refusal.isPresent()) {
                    return lapse(serving, store, checkpoint.get(), refusal.get(), replyTags);
                }
                attempt = checkpoint.get().attempt() + 1;
                resumes.incrementAndGet();
                if (!checkpoint.get().fingerprint().equals(compatibility.fingerprint())) {
                    resumesAcrossBuilds.incrementAndGet();
                }
                LOG.log(System.Logger.Level.INFO, runId + ": resuming attempt " + attempt + " after "
                        + checkpoint.get().resumePath() + " (seq " + checkpoint.get().seq() + ", version "
                        + checkpoint.get().agentVersion() + ", fingerprint " + checkpoint.get().fingerprint() + ")");
            }
            store.beginRun(runId, attempt);
        }
        Optional<String> cuedBy = pendingCancel(parts, runId, inputTags.getOrDefault(TASK_TAG, ""),
                inputTags.getOrDefault(FleetAgent.CALLER_PEER_TAG, ""));
        if (cuedBy.isPresent()) {
            // cancelled while no replica ran it (between replicas, or before it started)
            return canceled(parts, id, replyTags, cuedBy.get());
        }
        ATTEMPT.set(attempt);
        active.put(runId, new Active(Thread.currentThread(), inputTags.getOrDefault(TASK_TAG, ""), serving.name(),
                inputTags.getOrDefault(FleetAgent.CALLER_PEER_TAG, "")));
        try {
            AgentRunResult<O> result = served.result((I) entry, id);
            attempts.remove(runId);
            Object output = result.output();
            if (output == null) {
                return null;
            }
            if (!serving.outputType().isInstance(output)) {
                return failed(serving, runId, replyTags, "the agent returned a " + output.getClass().getName()
                        + ", not the serving's " + serving.outputType().getName());
            }
            return replyTags.isEmpty() ? output : Tagged.of(output, replyTags);
        } catch (InteractionRequiredException e) {
            attempts.remove(runId);
            return interrupt(parts, e, runId, sessionId, replyTags, inputTags.getOrDefault(CALLER_TAG, ""));
        } catch (RunException e) {
            String by = cancelledBy.remove(runId);
            if (by != null) {
                attempts.remove(runId);
                Thread.interrupted(); // the cancel's interrupt is spent
                return canceled(parts, id, replyTags, by);
            }
            int failures = attempts.add(runId);
            if (failures >= serving.maxAttempts()) {
                attempts.remove(runId);
                if (store != null) {
                    store.delete(id);
                }
                return failed(serving, runId, replyTags, "failed " + failures + " time(s): " + rootMessage(e));
            }
            LOG.log(System.Logger.Level.WARNING, runId + ": attempt " + failures + " of " + serving.maxAttempts()
                    + " failed; the lease lapses and the run resumes from its checkpoint", e);
            throw e;
        } catch (RuntimeException e) {
            // a cancel's interrupt can surface outside the run's own failure (a wait on another thread)
            String by = cancelledBy.remove(runId);
            if (by != null) {
                attempts.remove(runId);
                Thread.interrupted();
                return canceled(parts, id, replyTags, by);
            }
            throw e;
        } finally {
            deactivate(runId);
            ATTEMPT.remove();
        }
    }

    /** The tag naming the A2A task an entry or result belongs to. */
    static final String TASK_TAG = "a2a.task";
    /** The tag naming the A2A task's authenticated caller. */
    static final String CALLER_TAG = "a2a.caller";

    private Object interrupt(Serving<?, ?> parts, InteractionRequiredException e, String runId, String sessionId,
                             Map<String, String> replyTags, String caller) {
        interrupted.incrementAndGet();
        Tagged<?> answer = parts.bridge().interrupted(e, runId, sessionId, replyTags, parts.store(), caller);
        if (answer.entry() instanceof AgentFailed) {
            failedAnswers.incrementAndGet();
        }
        return answer;
    }

    /**
     * Takes this serving's {@link AgentResume}s until its binding stops (SAA-H-03): any replica serving the agent may
     * take one, load the run's checkpoint and continue it.
     */
    private void resumeLoop(Serving<?, ?> parts, AgentBinder.Bound bound) {
        ai.badmonkey.agentspaces.api.space.Template<AgentResume> resumes = ai.badmonkey.agentspaces.api.space.Template
                .of(AgentResume.class).where("agent", ai.badmonkey.agentspaces.api.space.Matchers.eq(
                        parts.serving().name()));
        ai.badmonkey.agentspaces.api.space.Lease lease =
                ai.badmonkey.agentspaces.api.space.Lease.of(parts.serving().lease());
        try {
            while (bound.isAccepting()) {
                Optional<ai.badmonkey.agentspaces.api.space.TakenEntry<AgentResume>> taken;
                Map<ai.badmonkey.agentspaces.api.entry.EntryId, AgentId> writers = new java.util.HashMap<>();
                try {
                    // Wait without taking, note who wrote each answer (a taken entry no longer shows its writer),
                    // then take: an answer is checked against its run's caller (SAA-Q-SEC).
                    if (parts.space().read(resumes, java.time.Duration.ofSeconds(1)).isEmpty() || !bound.isAccepting()) {
                        continue;
                    }
                    for (Space.Entry<AgentResume> e : parts.space().readAllEntries(resumes, 64)) {
                        writers.put(e.entryId(), e.issuer());
                    }
                    taken = parts.space().take(resumes, lease, java.time.Duration.ZERO);
                } catch (RuntimeException e) {
                    if (!bound.isRunning()) {
                        return;
                    }
                    LOG.log(System.Logger.Level.DEBUG, parts.serving().name() + ": resume take failed", e);
                    continue;
                }
                if (taken.isPresent()) {
                    AgentId writer = writers.get(taken.get().entryId());
                    if (!bound.isRunning() || writer == null) {
                        // taken while the serving stopped, or arrived unseen between the read and the take: let the
                        // take lapse, so the answer comes back with its own writer (writing it again would make this
                        // replica its writer)
                        if (!bound.isRunning()) {
                            return;
                        }
                        continue;
                    }
                    try {
                        resume(parts, taken.get(), writer);
                    } catch (RuntimeException e) {
                        // one answer's trouble must not stop this replica taking answers: its take lapses
                        LOG.log(System.Logger.Level.WARNING, parts.serving().name() + ": an answer could not be"
                                + " handled; its take lapses and it is tried again", e);
                    }
                }
            }
        } finally {
            parts.bridge().close();
        }
    }

    @SuppressWarnings("unchecked")
    private <I, O> void resume(Serving<I, O> parts, ai.badmonkey.agentspaces.api.space.TakenEntry<AgentResume> taken,
                               AgentId writer) {
        AgentServing serving = parts.serving();
        SpaceCheckpointStore store = parts.store();
        AgentResume resume = taken.entry();
        String runId = resume.runId();
        Map<String, String> resumeTags = replyTags(taken.tags() == null ? Map.of() : taken.tags());
        // The answer claims the interrupt: one answer resumes the run, and a second, while or after it does, is stale.
        // The answer may reach this replica before the interrupt and its checkpoint do (they replicate in another
        // space), so the claim and the checkpoint wait up to the load timeout (SAA-Q-REL-04).
        Space interrupts = group.space(checkpoints.space());
        java.time.Duration wait = loadWait(serving);
        long deadline = System.nanoTime() + wait.toNanos();
        ai.badmonkey.agentspaces.api.space.Template<AgentInterrupt> ofRun = ai.badmonkey.agentspaces.api.space
                .Template.of(AgentInterrupt.class).where("runId", ai.badmonkey.agentspaces.api.space.Matchers.eq(runId));
        // Only an interrupt a replica of the serving wrote is believed (its answer type picks the class an answer
        // decodes to): read the trusted copies, then claim one of them.
        interrupts.read(ofRun, wait);
        List<AgentInterrupt> believed = parts.bridge().trusted(ofRun);
        long left = Math.max(0, deadline - System.nanoTime());
        Optional<ai.badmonkey.agentspaces.api.space.TakenEntry<AgentInterrupt>> claim = believed.isEmpty()
                ? Optional.empty() : interrupts.take(ofRun,
                        ai.badmonkey.agentspaces.api.space.Lease.of(serving.lease()), java.time.Duration.ofNanos(left));
        if (claim.isPresent() && !believed.contains(claim.get().entry())) {
            completeQuietly(interrupts, claim.get()); // a forged copy: removed, and this answer is tried again
            forgedDecisions.incrementAndGet();
            return;
        }
        Optional<AgentInterrupt> interrupt = claim.map(ai.badmonkey.agentspaces.api.space.TakenEntry::entry);
        Map<String, String> tags = !resumeTags.isEmpty() ? resumeTags
                : interrupt.map(AgentInterrupt::replyTags).orElse(Map.of());
        Optional<AgentCheckpoint> checkpoint = claim.isPresent()
                ? awaitInterrupted(interrupts, store, runId, deadline) : store.latest(runId);
        if (claim.isPresent() && !isInterrupted(checkpoint)) {
            // The run waits for this answer, but its interrupted checkpoint has not arrived: give the interrupt back
            // and let the answer's take lapse, so a later attempt, here or on another replica, finds both.
            giveBack(interrupts, claim.get(), runId, serving);
            lateCheckpoints.incrementAndGet();
            LOG.log(System.Logger.Level.WARNING, runId + ": an answer arrived before the run's checkpoint (waited "
                    + wait + "); its take lapses so a later attempt finds the checkpoint");
            return;
        }
        if (interrupt.isEmpty() && isInterrupted(checkpoint)) {
            // The run still waits at its question, and another answer holds the interrupt: resuming it now, or on a
            // replica that died (its claim lapses within a lease). Let this take lapse; a later attempt finds out.
            LOG.log(System.Logger.Level.INFO, runId + ": another answer holds the run's question; this answer's"
                    + " take lapses and is tried again");
            return;
        }
        if (interrupt.isEmpty() && checkpoint.isPresent()) {
            complete(parts, taken, failed(serving, runId, withoutTask(tags), "a stale answer: the run is not"
                    + " waiting for one (another answer resumed it)"));
            return;
        }
        if (interrupt.isEmpty() || checkpoint.isEmpty()) {
            complete(parts, taken, failed(serving, runId, tags, "the run expired: no live checkpoint is waiting for"
                    + " an answer (an interrupted run lives as long as its desk's question, or "
                    + checkpoints.interruptedLease() + " without a desk)"));
            return;
        }
        Runnable putBack = () -> giveBack(interrupts, claim.get(), runId, serving);
        String callerPeer = interrupt.get().replyTags().getOrDefault(FleetAgent.CALLER_PEER_TAG, "");
        if (!mayAct(parts, writer, callerPeer)) {
            // an answer from neither the run's caller nor a replica of the serving
            refusedAnswers.incrementAndGet();
            putBack.run();
            complete(parts, taken, failed(serving, runId, withoutTask(resumeTags), "an answer from " + writer
                    + ", which neither called this run nor serves it; the run keeps waiting"));
            return;
        }
        String sessionId = interrupt.get().sessionId().isEmpty() ? runId : interrupt.get().sessionId();
        RunIdentification id = new RunIdentification(sessionId, runId);
        String failure = taken.tags() == null ? null : taken.tags().get(InterruptBridge.FAILURE_TAG);
        // a rule's approval is the desk's alone, whatever answer-from says (SCU-S-06, review finding 10)
        boolean deskOnly = !interrupt.get().askId().isEmpty()
                && (failure != null || !serving.answerFrom().equals("either")
                || InterruptBridge.RULE_APPROVAL.equals(interrupt.get().shape()));
        // the desk's decision is carried by a replica's bridge: a resume naming the ask's id from anyone else (the
        // caller can read the id off the interrupt) is not the desk's (found by the 2026-12-10 review of
        // srad/springai-callback-updates.md; the hole predates it)
        boolean fromBridge = writer != null && trustedWriters(serving.name()).test(writer);
        if (deskOnly && (!resume.decisionRef().equals(interrupt.get().askId()) || !fromBridge)) {
            // only the desk's decision, carried by a replica's bridge under the ask's id, answers this run
            refusedAnswers.incrementAndGet();
            putBack.run();
            complete(parts, taken, failed(serving, runId, withoutTask(tags), "only the desk "
                    + interrupt.get().desk() + " answers this run; the run keeps waiting for its decision"));
            return;
        }
        if (!resume.decisionRef().isEmpty() && !resume.decisionRef().equals(interrupt.get().questionId())) {
            // an answer to another of this run's questions (an earlier one, answered late): the run asks this one
            refusedAnswers.incrementAndGet();
            putBack.run();
            complete(parts, taken, failed(serving, runId, withoutTask(tags), "a stale answer: it answers question "
                    + resume.decisionRef() + ", and the run now asks " + interrupt.get().questionId()
                    + "; the run keeps waiting"));
            return;
        }
        if (failure != null) {
            store.delete(id);
            interrupts.complete(claim.get());
            retireInterrupted(parts, runId);
            complete(parts, taken, failed(serving, runId, tags, failure));
            return;
        }
        Object value;
        try {
            value = InterruptBridge.decode(interrupt.get(), resume.valueJson(), parts.loader());
        } catch (IllegalArgumentException e) {
            refusedAnswers.incrementAndGet();
            putBack.run();
            askAgain(parts, interrupt.get(), tags);
            complete(parts, taken, failed(serving, runId, withoutTask(tags), e.getMessage()
                    + "; the run keeps waiting for a corrected answer"));
            return;
        }
        Optional<String> refusal = parts.compatibility().refuse(checkpoint.get());
        if (refusal.isPresent()) {
            LOG.log(System.Logger.Level.WARNING, runId + ": this build cannot continue the run (" + refusal.get()
                    + "); leaving its answer to another replica");
            putBack.run();
            return; // the take lapses and another replica takes the answer
        }
        Optional<String> cuedBy = pendingCancel(parts, runId, tags.getOrDefault(TASK_TAG, ""),
                tags.getOrDefault(FleetAgent.CALLER_PEER_TAG, ""));
        if (cuedBy.isPresent()) {
            completeQuietly(interrupts, claim.get());
            parts.bridge().cancelAsk(interrupt.get());
            retireInterrupted(parts, runId);
            complete(parts, taken, canceled(parts, id, tags, cuedBy.get()));
            return;
        }
        retireInterrupted(parts, runId); // an A2A task waiting for input is working again
        int attempt = checkpoint.get().attempt() + 1;
        store.beginRun(runId, attempt);
        ATTEMPT.set(attempt);
        TakeContext.bind(new TakeContext(taken, serving.lease(), group.identity().agent(serving.name()),
                serving.space().isEmpty() ? group.spaceNames().iterator().next() : serving.space()));
        runs.incrementAndGet();
        answered.incrementAndGet();
        active.put(runId, new Active(Thread.currentThread(), tags.getOrDefault(TASK_TAG, ""), serving.name(),
                tags.getOrDefault(FleetAgent.CALLER_PEER_TAG, "")));
        Thread keeper = keepClaimed(claim.get(), serving.lease());
        LOG.log(System.Logger.Level.INFO, runId + ": resuming with an answer"
                + (resume.decisionRef().isEmpty() ? "" : " from desk ask " + resume.decisionRef()));
        try {
            AgentRunResult<O> result = parts.served().resumeResult(id, value);
            resumeFailures.remove(runId);
            completeQuietly(interrupts, claim.get());
            Object output = result.output();
            if (output != null && !serving.outputType().isInstance(output)) {
                complete(parts, taken, failed(serving, runId, tags, "the agent returned a "
                        + output.getClass().getName() + ", not the serving's " + serving.outputType().getName()));
                return;
            }
            complete(parts, taken, output == null ? null : Tagged.of(output, tags));
        } catch (InteractionRequiredException e) {
            resumeFailures.remove(runId);
            completeQuietly(interrupts, claim.get());
            complete(parts, taken, interrupt(parts, e, runId, sessionId, tags, tags.getOrDefault(CALLER_TAG, "")));
        } catch (RuntimeException e) {
            String by = cancelledBy.remove(runId);
            if (by != null) {
                resumeFailures.remove(runId);
                Thread.interrupted();
                completeQuietly(interrupts, claim.get());
                complete(parts, taken, canceled(parts, id, tags, by));
                return;
            }
            // Retry only while the run still waits at its question: once a step past it has been saved, the
            // answer cannot resume it again, and a run that keeps failing ends after max-attempts.
            boolean stillAsking = isInterrupted(store.latest(runId));
            int failures = resumeFailures.add(runId);
            if (!stillAsking || failures >= serving.maxAttempts()) {
                resumeFailures.remove(runId);
                completeQuietly(interrupts, claim.get());
                store.delete(id);
                complete(parts, taken, failed(serving, runId, tags, "resuming the run failed"
                        + (stillAsking ? " " + failures + " time(s)" : " after it moved past its question")
                        + ": " + rootMessage(e)));
                return;
            }
            putBack.run();
            LOG.log(System.Logger.Level.WARNING, runId + ": resuming with an answer failed (" + failures + " of "
                    + serving.maxAttempts() + "); the answer's take lapses and the run is resumed again", e);
        } finally {
            keeper.interrupt();
            deactivate(runId);
            TakeContext.unbind();
            ATTEMPT.remove();
        }
    }

    /** Gives a claimed interrupt back for the next answer, for as long as the run's question lives. */
    private void giveBack(Space interrupts, ai.badmonkey.agentspaces.api.space.TakenEntry<AgentInterrupt> claim,
                          String runId, AgentServing serving) {
        AgentInterrupt interrupt = claim.entry();
        // a desk's question lives as long as the desk was given, when the serving names it (SAA-K-04)
        java.time.Duration keep = !interrupt.desk().isEmpty() && serving.interruptWithin() != null
                ? serving.interruptWithin().plus(java.time.Duration.ofMinutes(5)) : checkpoints.interruptedLease();
        try {
            interrupts.complete(claim, interrupt, ai.badmonkey.agentspaces.api.space.Lease.of(keep),
                    Map.of(SpaceCheckpointStore.RUN_TAG, runId));
        } catch (RuntimeException e) {
            // the claim lapsed first: the interrupt is back in the space already
            LOG.log(System.Logger.Level.DEBUG, runId + ": the interrupt's claim had lapsed", e);
        }
    }

    private static void completeQuietly(Space space, ai.badmonkey.agentspaces.api.space.TakenEntry<?> claim) {
        try {
            space.complete(claim);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "a claim had lapsed before it was completed", e);
        }
    }

    /** Renews a claim with the run, every third of its lease, until the returned thread is interrupted. */
    private static Thread keepClaimed(ai.badmonkey.agentspaces.api.space.TakenEntry<?> claim,
                                     java.time.Duration lease) {
        return Thread.ofVirtual().name("interrupt-claim").start(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(lease.dividedBy(3));
                    claim.renew(lease);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "an interrupt claim could not be renewed", e);
            }
        });
    }

    /** The question again for an A2A task, after a refused answer took it: the task asks for input again. */
    private void askAgain(Serving<?, ?> parts, AgentInterrupt interrupt, Map<String, String> tags) {
        if (!tags.containsKey(TASK_TAG)) {
            return;
        }
        AgentInterrupted again = new AgentInterrupted(interrupt.runId(), interrupt.agent(), interrupt.question(),
                interrupt.answerType(), interrupt.payloadJson(), interrupt.desk().isEmpty() ? "caller"
                        : ai.badmonkey.agentspaces.constraints.Constraint.namesRole(interrupt.desk()) ? interrupt.desk()
                        : parts.serving().answerFrom(), interrupt.desk(), interrupt.questionId());
        parts.space().write(again, InterruptBridge.resultLease(), tags);
    }

    /** Reply tags without the A2A task's, for answers that do not end the task (a refusal, a stale answer). */
    private static Map<String, String> withoutTask(Map<String, String> tags) {
        Map<String, String> without = new LinkedHashMap<>(tags);
        without.remove(TASK_TAG);
        return without;
    }

    /**
     * Failure counts per run on this replica. A run that failed here and then finished on another replica never comes
     * back to clear its count, so a count idle for longer than a checkpoint lives is forgotten.
     */
    private static final class Failures {
        private record Count(int failures, long atNanos) {
        }

        private final Map<String, Count> counts = new ConcurrentHashMap<>();
        private final java.util.function.Supplier<java.time.Duration> forgetAfter;

        Failures(java.util.function.Supplier<java.time.Duration> forgetAfter) {
            this.forgetAfter = forgetAfter;
        }

        /** Counts one more failure of a run and returns its count. */
        int add(String runId) {
            long now = System.nanoTime();
            long forget = forgetAfter.get().toNanos();
            counts.values().removeIf(c -> now - c.atNanos() > forget); // failures are rare: a sweep per failure
            return counts.merge(runId, new Count(1, now), (old, one) -> new Count(old.failures() + 1, now))
                    .failures();
        }

        void remove(String runId) {
            counts.remove(runId);
        }
    }

    /** How long an answer waits for its run's interrupt and checkpoint: the load timeout, within half the lease. */
    private java.time.Duration loadWait(AgentServing serving) {
        java.time.Duration half = serving.lease().dividedBy(2);
        return checkpoints.loadTimeout().compareTo(half) < 0 ? checkpoints.loadTimeout() : half;
    }

    private static boolean isInterrupted(Optional<AgentCheckpoint> checkpoint) {
        return checkpoint.isPresent() && AgentCheckpoint.INTERRUPTED.equals(checkpoint.get().state());
    }

    /** The run's newest trusted checkpoint, waiting until it is the interrupted one or the deadline passes. */
    private static Optional<AgentCheckpoint> awaitInterrupted(Space space, SpaceCheckpointStore store, String runId,
                                                            long deadline) {
        Optional<AgentCheckpoint> checkpoint = store.latest(runId);
        ai.badmonkey.agentspaces.api.space.Template<AgentCheckpoint> interrupted = ai.badmonkey.agentspaces.api.space
                .Template.of(AgentCheckpoint.class)
                .whereTag(SpaceCheckpointStore.RUN_TAG, ai.badmonkey.agentspaces.api.space.Matchers.eq(runId))
                .where("state", ai.badmonkey.agentspaces.api.space.Matchers.eq(AgentCheckpoint.INTERRUPTED));
        while (!isInterrupted(checkpoint)) {
            long left = deadline - System.nanoTime();
            if (left <= 0 || space.read(interrupted, java.time.Duration.ofNanos(left)).isEmpty()) {
                return checkpoint;
            }
            checkpoint = store.latest(runId);
            if (!isInterrupted(checkpoint)) {
                return checkpoint; // an interrupted checkpoint from an untrusted writer: no use waiting for it
            }
        }
        return checkpoint;
    }

    private void complete(Serving<?, ?> parts, ai.badmonkey.agentspaces.api.space.TakenEntry<AgentResume> taken,
                          Object result) {
        if (result == null) {
            parts.space().complete(taken);
        } else if (result instanceof Tagged<?> tagged) {
            parts.space().complete(taken, tagged.entry(), InterruptBridge.resultLease(), tagged.tags());
        } else {
            parts.space().complete(taken, result, InterruptBridge.resultLease());
        }
    }

    /**
     * Watches the serving's space for {@link AgentCancel} (SAA-A-06): a run this replica executes is interrupted and
     * answers {@link AgentCanceled}; a run waiting for an answer is cancelled by the replica that takes the cue.
     */
    private void watchCancels(Serving<?, ?> parts, AgentBinder.Bound bound) {
        ai.badmonkey.agentspaces.api.space.Subscription[] subscription = new ai.badmonkey.agentspaces.api.space
                .Subscription[1];
        subscription[0] = parts.space().notify(ai.badmonkey.agentspaces.api.space.Template.of(AgentCancel.class),
                (ai.badmonkey.agentspaces.api.space.SpaceEvent<AgentCancel> event) -> {
                    if (!bound.isRunning()) {
                        if (subscription[0] != null) {
                            subscription[0].close();
                        }
                        return;
                    }
                    if (event.kind() == ai.badmonkey.agentspaces.api.space.SpaceEvent.Kind.WRITTEN) {
                        AgentCancel cue = event.entry();
                        if (cue.agent().isEmpty() || cue.agent().equals(parts.serving().name())) {
                            AgentId writer = event.issuer();
                            Thread.ofVirtual().start(() -> cancel(parts, cue, writer));
                        }
                    }
                }, ai.badmonkey.agentspaces.api.space.Lease.of(java.time.Duration.ofDays(365)));
    }

    private void cancel(Serving<?, ?> parts, AgentCancel cue, AgentId writer) {
        // A run this replica is executing: interrupt it; the run answers AgentCanceled.
        for (Map.Entry<String, Active> run : active.entrySet()) {
            Active a = run.getValue();
            if (!a.serving().equals(parts.serving().name())) {
                continue;
            }
            if (run.getKey().equals(cue.runId()) || (!cue.taskId().isEmpty() && cue.taskId().equals(a.taskId()))) {
                if (!mayAct(parts, writer, a.callerPeer())) {
                    refusedCancels.incrementAndGet();
                    LOG.log(System.Logger.Level.WARNING, run.getKey() + ": ignored a cancel from " + writer
                            + ", which neither called this run nor serves it");
                    return;
                }
                if (takeCue(parts, cue)) {
                    cancelledBy.put(run.getKey(), cue.by());
                    // the take of the cue is slow: interrupt only if the same run still runs on that thread, which
                    // the binder reuses for its next entry once this run ends
                    synchronized (a) {
                        if (active.get(run.getKey()) == a) {
                            a.thread().interrupt();
                            LOG.log(System.Logger.Level.INFO, run.getKey() + ": cancelled by " + cue.by());
                        } else {
                            cancelledBy.remove(run.getKey());
                        }
                    }
                }
                return;
            }
        }
        // A run waiting for an answer: whichever replica takes the cue cancels it.
        Space interrupts;
        try {
            interrupts = group.space(checkpoints.space());
        } catch (IllegalArgumentException e) {
            return;
        }
        String runId = cue.runId();
        if (runId.isEmpty() && !cue.taskId().isEmpty()) {
            runId = parts.space().readAllEntries(ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupted.class)
                            .whereTag(TASK_TAG, ai.badmonkey.agentspaces.api.space.Matchers.eq(cue.taskId())), 16)
                    .stream().map(e -> e.value().runId()).findFirst().orElse("");
        }
        if (runId.isEmpty()) {
            return;
        }
        String waitingRun = runId;
        List<AgentInterrupt> asking = parts.bridge().trusted(ai.badmonkey.agentspaces.api.space.Template
                .of(AgentInterrupt.class).where("runId", ai.badmonkey.agentspaces.api.space.Matchers.eq(waitingRun)));
        if (asking.isEmpty() || !mayAct(parts, writer,
                asking.get(0).replyTags().getOrDefault(FleetAgent.CALLER_PEER_TAG, ""))) {
            if (!asking.isEmpty()) {
                refusedCancels.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, runId + ": ignored a cancel from " + writer
                        + ", which neither called this run nor serves it");
            }
            return;
        }
        Optional<ai.badmonkey.agentspaces.api.space.TakenEntry<AgentInterrupt>> waiting = interrupts.take(
                ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupt.class)
                        .where("runId", ai.badmonkey.agentspaces.api.space.Matchers.eq(runId)),
                ai.badmonkey.agentspaces.api.space.Lease.of(java.time.Duration.ofMinutes(1)), java.time.Duration.ZERO);
        if (waiting.isEmpty() || !takeCue(parts, cue)) {
            waiting.ifPresent(w -> interrupts.complete(w, w.entry(),
                    ai.badmonkey.agentspaces.api.space.Lease.of(checkpoints.interruptedLease()),
                    Map.of(SpaceCheckpointStore.RUN_TAG, w.entry().runId())));
            return;
        }
        AgentInterrupt interrupt = waiting.get().entry();
        interrupts.complete(waiting.get());
        parts.bridge().cancelAsk(interrupt);
        retireInterrupted(parts, runId);
        Object result = canceled(parts, new RunIdentification(interrupt.sessionId().isEmpty() ? runId
                : interrupt.sessionId(), runId), interrupt.replyTags(), cue.by());
        Tagged<?> tagged = (Tagged<?>) result;
        parts.space().write(tagged.entry(), InterruptBridge.resultLease(), tagged.tags());
        LOG.log(System.Logger.Level.INFO, runId + ": cancelled while waiting for an answer, by " + cue.by());
    }

    /**
     * Ends a run's registration under its lock, so a cancel that finds it afterwards does not interrupt the thread,
     * which the binder reuses; a cancel that interrupted it too late is cleared here.
     */
    private void deactivate(String runId) {
        Active a = active.get(runId);
        if (a != null) {
            synchronized (a) {
                active.remove(runId, a);
            }
        }
        if (cancelledBy.remove(runId) != null) {
            Thread.interrupted();
        }
    }

    /**
     * Whether a cancel or an answer may act on a run: its writer is the peer the run's caller named
     * ({@link FleetAgent#CALLER_PEER_TAG}) or a replica of the serving; a run whose caller named no peer (a client
     * that predates the tag) takes them from any member.
     */
    private boolean mayAct(Serving<?, ?> parts, AgentId writer, String callerPeer) {
        if (callerPeer == null || callerPeer.isEmpty()) {
            return true;
        }
        if (writer == null) {
            return false;
        }
        return writer.peer().value().equals(callerPeer) || trustedWriters(parts.serving().name()).test(writer);
    }

    /** A cancel cue written for this run before it started or while it moved between replicas: taken, its author. */
    private Optional<String> pendingCancel(Serving<?, ?> parts, String runId, String taskId, String callerPeer) {
        for (Space.Entry<AgentCancel> entry : parts.space().readAllEntries(
                ai.badmonkey.agentspaces.api.space.Template.of(AgentCancel.class), 64)) {
            AgentCancel cue = entry.value();
            boolean ours = cue.agent().isEmpty() || cue.agent().equals(parts.serving().name());
            boolean names = cue.runId().equals(runId) || (!taskId.isEmpty() && cue.taskId().equals(taskId));
            if (ours && names && mayAct(parts, entry.issuer(), callerPeer) && takeCue(parts, cue)) {
                LOG.log(System.Logger.Level.INFO, runId + ": cancelled by " + cue.by() + " before it ran here");
                return Optional.of(cue.by());
            }
        }
        return Optional.empty();
    }

    /** Takes a cancel cue, so it acts once. */
    private boolean takeCue(Serving<?, ?> parts, AgentCancel cue) {
        ai.badmonkey.agentspaces.api.space.Template<AgentCancel> template = ai.badmonkey.agentspaces.api.space.Template
                .of(AgentCancel.class).where("runId", ai.badmonkey.agentspaces.api.space.Matchers.eq(cue.runId()))
                .where("taskId", ai.badmonkey.agentspaces.api.space.Matchers.eq(cue.taskId()));
        Optional<ai.badmonkey.agentspaces.api.space.TakenEntry<AgentCancel>> taken = parts.space().take(template,
                ai.badmonkey.agentspaces.api.space.Lease.of(java.time.Duration.ofSeconds(30)), java.time.Duration.ZERO);
        taken.ifPresent(t -> parts.space().complete(t));
        return taken.isPresent();
    }

    private Tagged<AgentCanceled> canceled(Serving<?, ?> parts, RunIdentification id, Map<String, String> tags,
                                           String by) {
        if (parts.store() != null) {
            parts.store().delete(id);
        }
        retireInterrupt(id.runId());
        return Tagged.of(new AgentCanceled(id.runId(), parts.serving().name(), by), tags);
    }

    /** The {@link AgentInterrupted} results an A2A task shows while it waits, retired once the run moves on. */
    private void retireInterrupted(Serving<?, ?> parts, String runId) {
        for (Space.Entry<AgentInterrupted> e : parts.space().readAllEntries(
                ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupted.class)
                        .where("runId", ai.badmonkey.agentspaces.api.space.Matchers.eq(runId)), 16)) {
            if (e.tags() != null && e.tags().containsKey(TASK_TAG)) {
                parts.space().take(ai.badmonkey.agentspaces.api.space.Template.of(AgentInterrupted.class)
                                .where("runId", ai.badmonkey.agentspaces.api.space.Matchers.eq(runId))
                                .whereTag(TASK_TAG, ai.badmonkey.agentspaces.api.space.Matchers.eq(e.tags().get(TASK_TAG))),
                        ai.badmonkey.agentspaces.api.space.Lease.of(java.time.Duration.ofSeconds(30)),
                        java.time.Duration.ZERO).ifPresent(t -> parts.space().complete(t));
            }
        }
    }

    private void retireInterrupt(String runId) {
        Space space = group.space(checkpoints.space());
        ai.badmonkey.agentspaces.api.space.Template<AgentInterrupt> template = ai.badmonkey.agentspaces.api.space
                .Template.of(AgentInterrupt.class).where("runId", ai.badmonkey.agentspaces.api.space.Matchers.eq(runId));
        while (true) {
            Optional<ai.badmonkey.agentspaces.api.space.TakenEntry<AgentInterrupt>> t = space.take(template,
                    ai.badmonkey.agentspaces.api.space.Lease.of(java.time.Duration.ofSeconds(30)), java.time.Duration.ZERO);
            if (t.isEmpty()) {
                return;
            }
            space.complete(t.get());
        }
    }

    /** The space a serving takes from: its own, or the group's sole space. */
    private Space servingSpace(AgentServing serving) {
        if (!serving.space().isEmpty()) {
            return group.space(serving.space());
        }
        if (group.spaceNames().size() == 1) {
            return group.space(group.spaceNames().iterator().next());
        }
        throw new IllegalStateException("serving '" + serving.name() + "' names no space, and group '" + group.name()
                + "' has " + group.spaceNames().size() + " spaces: set the serving's space");
    }

    /** This build cannot continue the run: say so, let the take lapse, and end the run at the limit (§3.9). */
    private Object lapse(AgentServing serving, SpaceCheckpointStore store, AgentCheckpoint checkpoint, String reason,
                         Map<String, String> replyTags) {
        int earlier = store.lapses(checkpoint.runId());
        lapses.incrementAndGet();
        store.lapse(new AgentLapse(checkpoint.runId(), serving.name(), group.identity().peerId().value(),
                serving.version(), serving.compatibleFrom(), checkpoint.agentVersion(), reason,
                System.currentTimeMillis()));
        if (earlier + 1 >= checkpoints.incompatibleAttempts()) {
            return failed(serving, checkpoint.runId(), replyTags, "no replica could continue the run after "
                    + (earlier + 1) + " lapse(s); the last: " + reason + " (checkpoint kept until its lease ends)");
        }
        LOG.log(System.Logger.Level.WARNING, checkpoint.runId() + ": this build (" + serving.version() + ", from "
                + serving.compatibleFrom() + ") cannot continue it: " + reason + "; letting the take lapse ("
                + (earlier + 1) + " of " + checkpoints.incompatibleAttempts() + ")");
        throw new IncompatibleCheckpointException(checkpoint.runId() + ": " + reason);
    }

    /** A checkpoint's writer is believed when it is this peer, or a member whose card serves the same name. */
    private Predicate<AgentId> trustedWriters(String serving) {
        PeerId self = group.identity().peerId();
        return writer -> {
            if (writer == null) {
                return false;
            }
            if (writer.peer().equals(self)) {
                return true;
            }
            try {
                return !group.discovery().find(AgentCard.class, card -> card.issuer().equals(writer.peer())
                        && card.agent().localName().equals(serving)).isEmpty();
            } catch (IllegalStateException e) {
                return false; // a group without discovery believes only itself
            }
        };
    }

    private Tagged<AgentFailed> failed(AgentServing serving, String runId, Map<String, String> replyTags,
                                       String reason) {
        failedAnswers.incrementAndGet();
        LOG.log(System.Logger.Level.WARNING, runId + ": answered with AgentFailed: " + reason);
        return Tagged.of(new AgentFailed(runId, serving.name(), reason), replyTags);
    }

    private static Map<String, String> replyTags(Map<String, String> inputTags) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (String key : REPLY_TAGS) {
            String value = inputTags.get(key);
            if (value != null) {
                tags.put(key, value);
            }
        }
        return tags;
    }

    private static Map<String, String> meta(AgentServing serving, CheckpointCompatibility compatibility) {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put(FRAMEWORK, "spring-ai-agent");
        meta.put("saa.version", springAiAgentVersion());
        meta.put("saa.fingerprint", compatibility.fingerprint());
        meta.put("agent.version", serving.version());
        meta.put("agent.compatible-from", serving.compatibleFrom());
        return meta;
    }

    /** The Spring AI Agent version on the classpath, from its jar manifest, or the version this module was built on. */
    static String springAiAgentVersion() {
        String version = Agent.class.getPackage().getImplementationVersion();
        return version == null || version.isBlank() ? "0.8.0" : version;
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    /** Puts the attempt the server recorded into the run, where fleet calls read it. */
    private static final class AttemptHook implements RunHook {
        @Override
        public void onRunStart(ExecutionContext context) {
            Integer attempt = ATTEMPT.get();
            if (attempt != null) {
                context.setAttribute(FleetAgent.ATTEMPT, attempt);
            }
        }
    }

    /** Thrown to let a take lapse when this build cannot continue the run's checkpoint. */
    static final class IncompatibleCheckpointException extends RuntimeException {
        IncompatibleCheckpointException(String message) {
            super(message);
        }
    }

    /** Kept apart so the server loads without {@code spring-ai-agent-session}, which is optional. */
    private static final class Sessions {
        static void install(ExecutionPipeline.Builder pipeline, org.springframework.ai.session.SessionService service) {
            new org.springframework.ai.agent.session.SessionFeature(service).install(pipeline);
        }
    }
}
