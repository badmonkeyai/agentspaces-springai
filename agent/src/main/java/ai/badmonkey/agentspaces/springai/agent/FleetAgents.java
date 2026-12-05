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
import ai.badmonkey.agentspaces.agent.remote.Correlation;
import ai.badmonkey.agentspaces.agent.remote.RemoteActions;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.common.id.PeerId;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The fleet's card actions as Spring AI Agent agents (srad/agentspaces-springai-agent.md §3.1, SAA-C-02): a live
 * catalogue over the group's discovered cards, which makes a {@link FleetAgent} for an action by name or every agent
 * that produces a type.
 *
 * <pre>{@code
 * FleetAgents fleet = FleetAgents.over(spaces.group("desk"), identity.peerId());
 * Agent<Disruption, Option> rail = fleet.agent("rail", Disruption.class, Option.class);
 * }</pre>
 *
 * <p>Settings apply to the agents made after they are set. <b>Experimental</b>, as Spring AI Agent is.
 */
public final class FleetAgents {

    /** A fleet call's default wait, the same as Spring AI Agent's {@code A2ARemoteAgent} (SAA-C-03). */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);
    /** The default write lease of an input entry, as the core's remote actions use. */
    public static final Duration DEFAULT_WRITE_LEASE = Duration.ofMinutes(10);

    private final Supplier<List<FleetTarget>> targets;
    private volatile Duration timeout = DEFAULT_TIMEOUT;
    private volatile Duration writeLease = DEFAULT_WRITE_LEASE;
    private volatile Correlation fallback = Correlation.sharedFields();
    private volatile String callerPeer = "";

    /**
     * A catalogue over any source of targets; {@link #over(AgentSpaces.GroupContext, PeerId)} is the usual one.
     *
     * @param targets the live targets, read at every call
     */
    public FleetAgents(Supplier<List<FleetTarget>> targets) {
        this.targets = Objects.requireNonNull(targets, "targets");
    }

    /**
     * The catalogue over one group's discovered cards, never this peer's own.
     *
     * @param group the group
     * @param self  this peer
     * @return the catalogue
     */
    public static FleetAgents over(AgentSpaces.GroupContext group, PeerId self) {
        Objects.requireNonNull(group, "group");
        Objects.requireNonNull(self, "self");
        // Built at the first call, so the catalogue can be made before the group's discovery is wired.
        java.util.concurrent.atomic.AtomicReference<RemoteActions> actions = new java.util.concurrent.atomic.AtomicReference<>();
        FleetAgents agents = new FleetAgents(() -> actions.updateAndGet(a -> a != null ? a
                        : RemoteActions.over(group, self)).available().stream().map(FleetTarget::of).toList());
        agents.callerPeer = self.value();
        return agents;
    }

    /**
     * The catalogue over a configured remote-action registry (routes, result spaces, write lease).
     *
     * @param actions the registry
     * @return the catalogue
     */
    /**
     * {@link #over(AgentSpaces.GroupContext, PeerId)}, with this peer's own cards too: a graph may call an agent
     * served in this very process (a served agent, an Embabel action), through the space as it calls any other, so
     * whichever replica holds the work, this one included, answers it.
     *
     * @param group the group
     * @param self  this peer, named on every call ({@link FleetAgent#CALLER_PEER_TAG})
     * @return the catalogue
     */
    public static FleetAgents overIncludingOwn(AgentSpaces.GroupContext group, PeerId self) {
        Objects.requireNonNull(group, "group");
        Objects.requireNonNull(self, "self");
        java.util.concurrent.atomic.AtomicReference<RemoteActions> actions = new java.util.concurrent.atomic.AtomicReference<>();
        // RemoteActions leaves out the cards of the peer it is given; a peer no card names leaves out none.
        FleetAgents agents = new FleetAgents(() -> actions.updateAndGet(a -> a != null ? a
                        : RemoteActions.over(group, NO_PEER)).available().stream().map(FleetTarget::of).toList());
        agents.callerPeer = self.value();
        return agents;
    }

    /** A peer id no card carries. */
    private static final PeerId NO_PEER = PeerId.of("none:include-own-cards");

    public static FleetAgents over(RemoteActions actions) {
        Objects.requireNonNull(actions, "actions");
        return new FleetAgents(() -> actions.available().stream().map(FleetTarget::of).toList());
    }

    /** How long a call waits for its result; default {@value #DEFAULT_TIMEOUT}. */
    public FleetAgents timeout(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("fleet-agent timeout must be positive: " + timeout);
        }
        this.timeout = timeout;
        return this;
    }

    /** The write lease of each input entry; default ten minutes. */
    public FleetAgents writeLease(Duration lease) {
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("fleet-agent write lease must be positive: " + lease);
        }
        this.writeLease = lease;
        return this;
    }

    /** How a result with no reply tag is matched to its request; default shared record fields. */
    public FleetAgents fallbackCorrelation(Correlation correlation) {
        this.fallback = Objects.requireNonNull(correlation, "correlation");
        return this;
    }

    /**
     * An agent for one action, resolved at every call.
     *
     * @param action the declared action name, the agent's name, or the remote-action name
     * @param in     the input entry type
     * @param out    the output entry type
     * @param <I>    the input type
     * @param <O>    the output type
     * @return the agent; it fails at call time when no live card offers the action
     */
    public <I, O> FleetAgent<I, O> agent(String action, Class<I> in, Class<O> out) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        Supplier<Optional<FleetTarget>> resolver = () -> resolve(action, in, out);
        String description = resolve(action, in, out).map(FleetTarget::description)
                .orElse("Fleet action " + action + ": takes a " + in.getSimpleName() + " and returns a "
                        + out.getSimpleName());
        return new FleetAgent<>(action, description, in, out, resolver, timeout, Lease.of(writeLease), fallback,
                null, callerPeer);
    }

    /**
     * One agent per live action that produces a type, named by its declared action name.
     *
     * @param out the output entry type
     * @param <O> the output type
     * @return the agents, in discovery order, one per distinct action name
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <O> List<FleetAgent<?, O>> producing(Class<O> out) {
        Objects.requireNonNull(out, "out");
        Map<String, FleetTarget> byAction = new LinkedHashMap<>();
        for (FleetTarget target : targets.get()) {
            if (target.outputType() == out) {
                byAction.putIfAbsent(target.action() + "|" + target.inputType().getName(), target);
            }
        }
        List<FleetAgent<?, O>> agents = new ArrayList<>();
        for (FleetTarget target : byAction.values()) {
            agents.add((FleetAgent<?, O>) agent(target.action(), (Class) target.inputType(), out));
        }
        return agents;
    }

    /** The live target for an action, if any card offers it with these types. */
    Optional<FleetTarget> resolve(String action, Class<?> in, Class<?> out) {
        List<FleetTarget> live = targets.get();
        for (FleetTarget target : live) {
            if (target.inputType() == in && target.outputType() == out && target.answersTo(action)) {
                // every replica of the agent may answer: an untagged result counts from any of their peers
                java.util.Set<String> replicas = new java.util.HashSet<>();
                for (FleetTarget other : live) {
                    if (other.agent().equals(target.agent()) && other.inputType() == in && other.outputType() == out
                            && other.answersTo(action)) {
                        replicas.addAll(other.issuerPeers());
                    }
                }
                return Optional.of(target.issuerPeers().isEmpty() ? target : target.withIssuerPeers(replicas));
            }
        }
        return Optional.empty();
    }
}
