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
import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.common.id.AgentId;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.agent.ResumeState;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.checkpoint.CheckpointStore;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Spring AI Agent's {@link CheckpointStore} over a replicated space (srad/agentspaces-springai-agent.md §3.4,
 * SAA-K-01 to K-07): each checkpoint is an {@link AgentCheckpoint} entry tagged {@code aspace.run=<runId>}, so a
 * replica that takes a run another replica started finds where it stands and Spring AI Agent resumes it after the last
 * completed step.
 *
 * <ul>
 *   <li><b>Two live checkpoints per run.</b> A save writes the next {@code seq} and keeps the previous one; older
 *   entries are taken in the background (or lapse with their lease). A read takes the highest {@code seq}, so a
 *   replica the newest copy has not reached yet resumes from the one before and re-runs one step (SAA-Q-REL-02).</li>
 *   <li><b>A head per run.</b> Each save also writes an inline {@link AgentCheckpointHead} naming the newest
 *   {@code seq}. A body the space escalated to the content swarm or the block exchange is invisible until it
 *   arrives; {@link #load} waits for the one the head names, and the served agent lets the take lapse when it does not
 *   come (SAA-Q-REL-03).</li>
 *   <li><b>Trusted writers only.</b> A read ignores, and counts, a checkpoint written by an agent the trust rule
 *   refuses: this replica, or a member whose card serves the same name (SAA-K-07).</li>
 *   <li><b>Bounded.</b> A body over {@code maxBytes} fails the save naming the cap (SAA-Q-SEC-05). A space configured
 *   with bulk payloads escalates large bodies to the content swarm itself (AS-077).</li>
 *   <li><b>Leased.</b> An active checkpoint lives {@code lease}; an expired one means an abandoned run.</li>
 * </ul>
 *
 * Keys are the run id alone: a run id is {@code <serving>:<entry id>}, unique across sessions. <b>Experimental</b>.
 */
public final class SpaceCheckpointStore implements CheckpointStore {

    /** The tag naming a checkpoint's or lapse's run. */
    public static final String RUN_TAG = "aspace.run";

    private static final System.Logger LOG = System.getLogger(SpaceCheckpointStore.class.getName());
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Space space;
    private final String agent;
    private final String fingerprint;
    private final String agentVersion;
    private final String format;
    private final Function<String, String> schemaOf;
    private final Predicate<AgentId> trusted;
    private final Duration lease;
    private final long maxBytes;
    private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();
    private final Map<String, Integer> attempts = new ConcurrentHashMap<>();

    /** Writes, bytes written, and checkpoints ignored for an untrusted writer (SAA-O-03). */
    final AtomicLong writes = new AtomicLong();
    final AtomicLong bytes = new AtomicLong();
    final AtomicLong untrusted = new AtomicLong();
    /** Loads that waited out the load wait for a checkpoint whose body did not arrive (SAA-Q-REL-03). */
    final AtomicLong unavailable = new AtomicLong();

    /**
     * A store for one serving.
     *
     * @param space        the checkpoint space
     * @param agent        the serving's name
     * @param fingerprint  this build's graph fingerprint
     * @param agentVersion this build's agent version
     * @param saaVersion   the Spring AI Agent version writing the body
     * @param schemaOf     the output type of the step a resume path ends at, or empty when unknown
     * @param trusted      whether a checkpoint's writer may be believed
     * @param lease        an active checkpoint's lease
     * @param maxBytes     the largest body accepted
     */
    public SpaceCheckpointStore(Space space, String agent, String fingerprint, String agentVersion, String saaVersion,
                                Function<String, String> schemaOf, Predicate<AgentId> trusted, Duration lease,
                                long maxBytes) {
        this.space = Objects.requireNonNull(space, "space");
        this.agent = Objects.requireNonNull(agent, "agent");
        this.fingerprint = Objects.requireNonNull(fingerprint, "fingerprint");
        this.agentVersion = Objects.requireNonNull(agentVersion, "agentVersion");
        this.format = "saa/" + Objects.requireNonNull(saaVersion, "saaVersion") + ";jackson3-json";
        this.schemaOf = Objects.requireNonNull(schemaOf, "schemaOf");
        this.trusted = Objects.requireNonNull(trusted, "trusted");
        this.lease = Objects.requireNonNull(lease, "lease");
        this.maxBytes = maxBytes;
    }

    /** The {@code format} this store writes. */
    public String format() {
        return format;
    }

    /**
     * Records which start of a run is under way, so its checkpoints carry it.
     *
     * @param runId   the run
     * @param attempt 1 for a first start, one more per resume
     */
    public void beginRun(String runId, int attempt) {
        attempts.put(runId, attempt);
    }

    @Override
    public void save(RunIdentification runId, ResumeState snapshot) {
        String run = runId.runId();
        byte[] body = JSON.writerFor(ResumeState.class).writeValueAsBytes(snapshot);
        if (body.length > maxBytes) {
            throw new IllegalStateException("checkpoint of run " + run + " is " + body.length + " bytes, over"
                    + " agentspaces.springai.agent.checkpoint.max-bytes (" + maxBytes + ")");
        }
        // past every checkpoint this run has written, readable or not: a head names one whose body has not arrived
        long seq = seqs.computeIfAbsent(run, r -> new AtomicLong(Math.max(
                latest(r).map(AgentCheckpoint::seq).orElse(0L), expected(r)))).incrementAndGet();
        String path = pathOf(snapshot);
        AgentCheckpoint checkpoint = new AgentCheckpoint(run, agent, seq, attempts.getOrDefault(run, 1), fingerprint,
                agentVersion, path, schemaOf.apply(path), format, AgentCheckpoint.ACTIVE, body,
                System.currentTimeMillis());
        space.write(checkpoint, Lease.of(lease), Map.of(RUN_TAG, run));
        // the head travels inline whatever the body's size, so a replica the body has not reached still learns of it
        // and waits for it rather than re-running the steps it covers (SAA-Q-REL-03)
        space.write(new AgentCheckpointHead(run, agent, seq, checkpoint.writtenMillis()), Lease.of(lease),
                Map.of(RUN_TAG, run));
        writes.incrementAndGet();
        bytes.addAndGet(body.length);
        // keep the previous checkpoint too: a replica that has not yet received this one resumes from the one
        // before, re-running one step rather than the whole run (SAA-Q-REL-02)
        Thread.ofVirtual().name("checkpoint-supersede-" + run).start(() -> {
            takeAll(run, seq - 1);
            takeHeads(run, seq);
        });
    }

    @Override
    public @Nullable ResumeState getLatestSnapshot(RunIdentification runId) {
        return latest(runId.runId()).map(c -> JSON.readValue(c.body(), ResumeState.class)).orElse(null);
    }

    @Override
    public void delete(RunIdentification runId) {
        String run = runId.runId();
        seqs.remove(run);
        attempts.remove(run);
        takeAll(run, Long.MAX_VALUE);
        takeHeads(run, Long.MAX_VALUE);
        takeLapses(run);
    }

    /**
     * The run's newest checkpoint from a trusted writer.
     *
     * @param runId the run id
     * @return the checkpoint, or empty
     */
    public Optional<AgentCheckpoint> latest(String runId) {
        List<Space.Entry<AgentCheckpoint>> listed = space.readAllEntries(Template.of(AgentCheckpoint.class)
                .whereTag(RUN_TAG, Matchers.eq(runId)), 1_000);
        List<AgentCheckpoint> believed = new ArrayList<>();
        for (Space.Entry<AgentCheckpoint> entry : listed) {
            if (trusted.test(entry.issuer())) {
                believed.add(entry.value());
            } else {
                untrusted.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "ignored a checkpoint of run " + runId + " written by "
                        + entry.issuer() + ", which does not serve '" + agent + "'");
            }
        }
        return believed.stream().max(Comparator.comparingLong(AgentCheckpoint::seq));
    }

    /**
     * The sequence number of the newest checkpoint the run's heads name, from trusted writers; 0 when none does.
     *
     * @param runId the run id
     * @return the newest head's {@code seq}
     */
    public long expected(String runId) {
        return space.readAllEntries(Template.of(AgentCheckpointHead.class).whereTag(RUN_TAG, Matchers.eq(runId)), 1_000)
                .stream().filter(e -> trusted.test(e.issuer())).mapToLong(e -> e.value().seq()).max().orElse(0L);
    }

    /**
     * The run's newest checkpoint, waiting up to {@code wait} for the one its head names (SAA-Q-REL-03). Each read asks
     * the space for the missing body again, so the content swarm or the block exchange fetches it from any holder
     * with its own backoff; between reads this waits 50 ms doubling to 1 s, with jitter.
     *
     * @param runId the run id
     * @param wait  the longest wait for the newest checkpoint's body
     * @return the newest checkpoint, or empty when the run has none
     * @throws CheckpointUnavailableException when the head names a checkpoint that did not become readable in time
     */
    public Optional<AgentCheckpoint> load(String runId, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        long pause = 50;
        while (true) {
            Optional<AgentCheckpoint> latest = latest(runId);
            long readable = latest.map(AgentCheckpoint::seq).orElse(0L);
            long expected = expected(runId);
            if (readable >= expected) {
                return latest;
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                unavailable.incrementAndGet();
                throw new CheckpointUnavailableException(runId, expected, readable, wait);
            }
            long sleep = Math.min(pause + java.util.concurrent.ThreadLocalRandom.current().nextLong(pause / 2 + 1),
                    Duration.ofNanos(left).toMillis() + 1);
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CheckpointUnavailableException(runId, expected, readable, wait);
            }
            pause = Math.min(pause * 2, 1_000);
        }
    }

    /**
     * Gives up waiting for a run's newest checkpoint after the configured lapses (SAA-Q-REL-03): the heads above the
     * newest readable checkpoint are taken, and the next save numbers past every checkpoint the run has written, so
     * a body that arrives later is never mistaken for a newer state.
     *
     * @param runId the run id
     * @return the newest readable checkpoint, to resume from, or empty to restart from the input
     */
    public Optional<AgentCheckpoint> giveUp(String runId) {
        long expected = expected(runId);
        Optional<AgentCheckpoint> latest = latest(runId);
        seqs.compute(runId, (r, n) -> new AtomicLong(Math.max(expected, n == null ? 0 : n.get())));
        takeHeads(runId, Long.MAX_VALUE);
        return latest;
    }

    /**
     * Marks a run's newest checkpoint interrupted and keeps it for as long as its answer may take (SAA-H-01).
     *
     * @param runId the run
     * @param keep  how long the checkpoint lives from now
     * @return whether the run had a checkpoint to keep
     */
    public boolean markInterrupted(String runId, Duration keep) {
        Optional<AgentCheckpoint> latest = latest(runId);
        if (latest.isEmpty()) {
            return false;
        }
        AgentCheckpoint c = latest.get();
        Optional<TakenEntry<AgentCheckpoint>> taken = space.take(Template.of(AgentCheckpoint.class)
                .whereTag(RUN_TAG, Matchers.eq(runId)).where("seq", Matchers.eq(c.seq())), Lease.of(Duration.ofSeconds(30)),
                Duration.ofSeconds(5));
        AgentCheckpoint interrupted = new AgentCheckpoint(c.runId(), c.agent(), c.seq(), c.attempt(), c.fingerprint(),
                c.agentVersion(), c.resumePath(), c.resumeSchema(), c.format(), AgentCheckpoint.INTERRUPTED, c.body(),
                System.currentTimeMillis());
        if (taken.isPresent()) {
            space.complete(taken.get(), interrupted, Lease.of(keep), Map.of(RUN_TAG, runId));
        } else {
            space.write(interrupted, Lease.of(keep), Map.of(RUN_TAG, runId));
        }
        return true;
    }

    /**
     * Records that this replica will not continue a run (§3.9).
     *
     * @param lapse the refusal
     */
    public void lapse(AgentLapse lapse) {
        space.write(lapse, Lease.of(lease), Map.of(RUN_TAG, lapse.runId()));
    }

    /**
     * How many replicas have refused the run so far.
     *
     * @param runId the run id
     * @return the count of trusted lapses
     */
    public int lapses(String runId) {
        return (int) space.readAllEntries(Template.of(AgentLapse.class).whereTag(RUN_TAG, Matchers.eq(runId)), 1_000)
                .stream().filter(e -> trusted.test(e.issuer())).count();
    }

    /** The resume state's names, root first, joined by {@code /}. */
    static String pathOf(ResumeState state) {
        StringBuilder path = new StringBuilder();
        for (ResumeState s = state; s != null; s = s.hasChild() ? s.getChild() : null) {
            if (!path.isEmpty()) {
                path.append('/');
            }
            path.append(s.getName());
        }
        return path.toString();
    }

    /** Takes the run's checkpoints below {@code belowSeq}: superseded ones after a save, all of them on delete. */
    private void takeAll(String run, long belowSeq) {
        try {
            Template<AgentCheckpoint> old = Template.of(AgentCheckpoint.class).whereTag(RUN_TAG, Matchers.eq(run))
                    .where("seq", Matchers.lt(belowSeq));
            Optional<TakenEntry<AgentCheckpoint>> taken;
            while ((taken = space.take(old, Lease.of(Duration.ofSeconds(30)), Duration.ofMillis(10))).isPresent()) {
                space.complete(taken.get());
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "superseded checkpoints of " + run + " left to lapse", e);
        }
    }

    /** Takes the run's heads below {@code belowSeq}. */
    private void takeHeads(String run, long belowSeq) {
        try {
            Template<AgentCheckpointHead> old = Template.of(AgentCheckpointHead.class)
                    .whereTag(RUN_TAG, Matchers.eq(run)).where("seq", Matchers.lt(belowSeq));
            Optional<TakenEntry<AgentCheckpointHead>> taken;
            while ((taken = space.take(old, Lease.of(Duration.ofSeconds(30)), Duration.ofMillis(10))).isPresent()) {
                space.complete(taken.get());
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "superseded heads of " + run + " left to lapse", e);
        }
    }

    private void takeLapses(String run) {
        try {
            Template<AgentLapse> lapses = Template.of(AgentLapse.class).whereTag(RUN_TAG, Matchers.eq(run));
            Optional<TakenEntry<AgentLapse>> taken;
            while ((taken = space.take(lapses, Lease.of(Duration.ofSeconds(30)), Duration.ofMillis(10))).isPresent()) {
                space.complete(taken.get());
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "lapses of " + run + " left to lapse", e);
        }
    }
}
