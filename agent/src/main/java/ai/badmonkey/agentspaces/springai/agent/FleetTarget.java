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

import ai.badmonkey.agentspaces.agent.remote.RemoteAction;
import ai.badmonkey.agentspaces.api.ad.CardAction;
import ai.badmonkey.agentspaces.api.space.Space;

import java.util.Map;
import java.util.Objects;

/**
 * One card action a {@link FleetAgent} can call: the action's names, its typed input and output, the spaces the
 * input goes to and the result comes back in, and the tags that address an implied take (SPEC §10.6). Built from a
 * live {@link RemoteAction} by {@link #of(RemoteAction)}; tests build it over a {@code LocalSpace}.
 *
 * @param action      the card action's declared name, or the remote action's name for an older card
 * @param agent       the advertising agent's local name
 * @param remoteName  the core's stable remote-action name, {@code <agent>_<InputType>}
 * @param description the card's description (sanitized by the core), never blank
 * @param inputType   the entry type written
 * @param outputType  the entry type awaited
 * @param taskSpace   the space the input is written to
 * @param resultSpace the space the result is awaited in
 * @param addressTags the tags the action's kind requires on its input ({@code aspace.action} for an implied take)
 * @param servedAgent whether the card is a served Spring AI Agent's, which a cancel asks to stop (SAA-C-04)
 * @param issuerPeers the peers that publish this agent's card (its replicas), whose workers write its results; empty
 *                    when unknown
 */
public record FleetTarget(String action, String agent, String remoteName, String description,
                          Class<?> inputType, Class<?> outputType, Space taskSpace, Space resultSpace,
                          Map<String, String> addressTags, boolean servedAgent, java.util.Set<String> issuerPeers) {

    public FleetTarget {
        Objects.requireNonNull(action, "action");
        issuerPeers = issuerPeers == null ? java.util.Set.of() : java.util.Set.copyOf(issuerPeers);
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(inputType, "inputType");
        Objects.requireNonNull(outputType, "outputType");
        Objects.requireNonNull(taskSpace, "taskSpace");
        Objects.requireNonNull(resultSpace, "resultSpace");
        remoteName = remoteName == null ? action : remoteName;
        description = description == null || description.isBlank()
                ? "Fleet action " + action + " of " + agent + ": takes a " + inputType.getSimpleName()
                + " and returns a " + outputType.getSimpleName()
                : description;
        addressTags = addressTags == null ? Map.of() : Map.copyOf(addressTags);
    }

    /** A target whose card does not say it is a served Spring AI Agent. */
    public FleetTarget(String action, String agent, String remoteName, String description, Class<?> inputType,
                       Class<?> outputType, Space taskSpace, Space resultSpace, Map<String, String> addressTags) {
        this(action, agent, remoteName, description, inputType, outputType, taskSpace, resultSpace, addressTags,
                false, java.util.Set.of());
    }

    /**
     * Adapts a live remote action.
     *
     * @param action the remote action
     * @return the target
     */
    public static FleetTarget of(RemoteAction action) {
        return new FleetTarget(action.declared().map(CardAction::name).orElse(action.name()),
                action.card().agent().localName(), action.name(), action.description(), action.inputType(),
                action.outputType(), action.taskSpace(), action.resultSpace(), action.tags(),
                "spring-ai-agent".equals(action.card().costHints() == null ? null
                        : action.card().costHints().get(FleetAgentServer.FRAMEWORK)),
                java.util.Set.of(action.card().issuer().value()));
    }

    /** This target, answered by the given peers' workers: every replica that publishes the agent's card. */
    public FleetTarget withIssuerPeers(java.util.Set<String> peers) {
        return new FleetTarget(action, agent, remoteName, description, inputType, outputType, taskSpace, resultSpace,
                addressTags, servedAgent, peers);
    }

    /**
     * Whether this target answers to a name: the declared action name, the agent's name, or the remote-action name.
     *
     * @param name the name a caller asked for
     * @return true when it matches
     */
    public boolean answersTo(String name) {
        return action.equals(name) || agent.equals(name) || remoteName.equals(name);
    }
}
