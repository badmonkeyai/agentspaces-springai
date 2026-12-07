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

import java.time.Duration;
import java.util.Objects;

/**
 * How one Spring AI Agent is served on the fleet (srad/agentspaces-springai-agent.md §3.2): the card action it
 * advertises, its typed input and output, its space and take lease, and how it identifies runs. A served agent is a
 * function: it claims only entries addressed to it ({@code aspace.action=<name>.<name>}) and advertises the kind
 * {@code embabel-action} (decision 9). A flow places it as a stage instead (SAA-S-08).
 *
 * @param name           the card's agent and action name, unique per peer
 * @param description    the action's description, which callers and tools show
 * @param inputType      the entry type the take matches
 * @param outputType     the result entry type
 * @param space          the space to take from, or empty for the group's sole space
 * @param lease          the take lease; {@link FleetLeaseFeature} renews it while the run makes progress
 * @param concurrency    concurrent runs per replica
 * @param session        whether Spring AI Agent's {@code SessionFeature} keeps the run's turns: {@code entry}, in the
 *                       session the input's {@code aspace.session} tag names; {@code none}, not at all (the agent keeps
 *                       its own, e.g. through {@code FleetSessionAdvisors}). Either way the run's
 *                       {@code RunIdentification.sessionId()} is the input's {@code aspace.session} tag when it has one,
 *                       so an interrupt and an A2A task carry the caller's session, and the run id when it has none
 * @param maxAttempts    failed attempts of one run on this replica before it answers {@link AgentFailed}
 * @param version        the agent's semantic version, carried on the card (§3.9)
 * @param compatibleFrom the oldest checkpoint version this build continues (§3.9)
 * @param checkpoint     whether runs checkpoint into the server's checkpoint space, so another replica resumes them
 * @param interruptDesk  the desk an interrupted run asks ({@code #name} or a full card id), or empty: the caller
 *                       answers (§3.5, SAA-H-02)
 * @param onReject       what a desk's rejection does: {@code fail} ends the run with {@link AgentFailed}; {@code resume}
 *                       resumes it with {@code false} or the decision, for interrupts that resume with one (SAA-H-06)
 * @param interruptWithin how long a desk has to answer, capped by the desk's {@code decide-within}; null for the
 *                       desk's own
 * @param answerFrom     who may answer an interrupt: {@code caller}, {@code desk} or {@code either}; empty for the
 *                       default, {@code desk} when a desk is named and {@code caller} otherwise (SAA-A-05)
 */
public record AgentServing(String name, String description, Class<?> inputType, Class<?> outputType, String space,
                           Duration lease, int concurrency, String session, int maxAttempts, String version,
                           String compatibleFrom, boolean checkpoint, String interruptDesk, String onReject,
                           Duration interruptWithin, String answerFrom) {

    /** The default take lease. */
    public static final Duration DEFAULT_LEASE = Duration.ofMinutes(1);

    public AgentServing {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(inputType, "inputType");
        Objects.requireNonNull(outputType, "outputType");
        description = description == null ? "" : description;
        space = space == null ? "" : space;
        lease = lease == null ? DEFAULT_LEASE : lease;
        session = session == null ? "entry" : session;
        version = version == null || version.isBlank() ? "0.0.0" : version;
        compatibleFrom = compatibleFrom == null || compatibleFrom.isBlank() ? majorFloor(version) : compatibleFrom;
        if (concurrency < 1) {
            throw new IllegalArgumentException("concurrency must be at least 1: " + name);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("max-attempts must be at least 1: " + name);
        }
        if (!session.equals("entry") && !session.equals("none")) {
            throw new IllegalArgumentException("session is 'entry' or 'none', not '" + session + "': " + name);
        }
        interruptDesk = interruptDesk == null ? "" : interruptDesk.strip();
        onReject = onReject == null || onReject.isBlank() ? "fail" : onReject;
        if (!onReject.equals("fail") && !onReject.equals("resume")) {
            throw new IllegalArgumentException("interrupt.on-reject is 'fail' or 'resume', not '" + onReject + "': "
                    + name);
        }
        answerFrom = answerFrom == null || answerFrom.isBlank() ? (interruptDesk.isEmpty() ? "caller" : "desk")
                : answerFrom.strip();
        if (!answerFrom.equals("caller") && !answerFrom.equals("desk") && !answerFrom.equals("either")) {
            throw new IllegalArgumentException("interrupt.answer-from is 'caller', 'desk' or 'either', not '"
                    + answerFrom + "': " + name);
        }
        if (!answerFrom.equals("caller") && interruptDesk.isEmpty()) {
            throw new IllegalArgumentException("interrupt.answer-from '" + answerFrom + "' needs interrupt.desk: "
                    + name);
        }
        if (interruptWithin != null && (interruptWithin.isNegative() || interruptWithin.isZero())) {
            throw new IllegalArgumentException("interrupt.within must be positive: " + name);
        }
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease must be positive: " + name);
        }
    }

    /**
     * A serving with the defaults: the group's sole space, a one-minute lease, one run at a time, the session from the
     * input's tag, three attempts, version {@code 0.0.0}, checkpoints on.
     */
    public static AgentServing of(String name, Class<?> in, Class<?> out) {
        return new AgentServing(name, "", in, out, "", DEFAULT_LEASE, 1, "entry", 3, "0.0.0", null, true, "", "fail",
                null, "");
    }

    public AgentServing withDescription(String description) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    public AgentServing withSpace(String space) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    public AgentServing withLease(Duration lease) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    public AgentServing withConcurrency(int concurrency) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    public AgentServing withMaxAttempts(int maxAttempts) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    public AgentServing withVersion(String version, String compatibleFrom) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    public AgentServing withCheckpoint(boolean checkpoint) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    /** The 0.8.0 phase 5 shape, with no interrupt desk. */
    public AgentServing(String name, String description, Class<?> inputType, Class<?> outputType, String space,
                        Duration lease, int concurrency, String session, int maxAttempts, String version,
                        String compatibleFrom, boolean checkpoint) {
        this(name, description, inputType, outputType, space, lease, concurrency, session, maxAttempts, version,
                compatibleFrom, checkpoint, "", "fail", null, "");
    }

    /** The 0.8.0 phase 6 shape, answered as the desk setting says. */
    public AgentServing(String name, String description, Class<?> inputType, Class<?> outputType, String space,
                        Duration lease, int concurrency, String session, int maxAttempts, String version,
                        String compatibleFrom, boolean checkpoint, String interruptDesk, String onReject,
                        Duration interruptWithin) {
        this(name, description, inputType, outputType, space, lease, concurrency, session, maxAttempts, version,
                compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, "");
    }

    /** Who may answer an interrupt: {@code caller}, {@code desk} or {@code either} (SAA-A-05). */
    public AgentServing withAnswerFrom(String answerFrom) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    /**
     * Interrupted runs ask a desk of people (SAA-H-02).
     *
     * @param desk   {@code #name} or the desk's full card id
     * @param within how long the desk has, capped by its {@code decide-within}; null for the desk's own
     * @return the serving
     */
    public AgentServing withInterruptDesk(String desk, Duration within) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, desk, onReject, within,
                answerFrom.equals("caller") ? "" : answerFrom);
    }

    /** What a desk's rejection does: {@code fail} or {@code resume} (SAA-H-06). */
    public AgentServing withOnReject(String onReject) {
        return new AgentServing(name, description, inputType, outputType, space, lease, concurrency, session,
                maxAttempts, version, compatibleFrom, checkpoint, interruptDesk, onReject, interruptWithin, answerFrom);
    }

    private static String majorFloor(String version) {
        String major = version.split("[.\\-+]", 2)[0];
        return major.chars().allMatch(Character::isDigit) && !major.isEmpty() ? major + ".0.0" : version;
    }
}
