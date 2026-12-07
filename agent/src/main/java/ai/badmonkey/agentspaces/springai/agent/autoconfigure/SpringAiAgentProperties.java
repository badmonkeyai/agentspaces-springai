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
package ai.badmonkey.agentspaces.springai.agent.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.List;

/**
 * The {@code agentspaces.springai.agent.*} properties (srad/agentspaces-springai-agent.md appendix C).
 * <b>Experimental</b>, as Spring AI Agent is. Nothing is served by default.
 *
 * @param enabled    whether the module contributes anything
 * @param fleetAgent the fleet agents' settings
 * @param checkpoint the checkpoint store's settings
 * @param serve      the agents to serve, each an {@code Agent} bean named by {@code bean}
 */
@ConfigurationProperties("agentspaces.springai.agent")
public record SpringAiAgentProperties(@DefaultValue("true") boolean enabled,
                                      @DefaultValue FleetAgentSettings fleetAgent,
                                      @DefaultValue Checkpoint checkpoint,
                                      List<Serve> serve) {

    public SpringAiAgentProperties {
        serve = serve == null ? List.of() : List.copyOf(serve);
    }

    /**
     * @param timeout    how long a fleet call waits for its result (SAA-C-03)
     * @param includeOwn whether calls reach agents and actions this process serves too, through the space
     */
    public record FleetAgentSettings(@DefaultValue("5m") Duration timeout, @DefaultValue("true") boolean includeOwn) {
    }

    /**
     * One served agent (SAA-S-04).
     *
     * @param name           the card's agent and action name; defaults to the bean name
     * @param bean           the {@code Agent} bean's name
     * @param input          the input entry type
     * @param output         the output entry type
     * @param description    the action's description; defaults to the agent's own
     * @param space          the space to take from; empty for the group's sole space
     * @param lease          the take lease
     * @param concurrency    concurrent runs per replica
     * @param session        {@code entry}: {@code SessionFeature} keeps the run's turns in the input's
     *                       {@code aspace.session}; {@code none}: no {@code SessionFeature}. Either way the run's session
     *                       id is that tag when the input has one
     * @param maxAttempts    failed attempts of one run on a replica before it answers {@code AgentFailed}
     * @param version        the agent's semantic version; defaults to {@code 0.0.0}
     * @param compatibleFrom the oldest checkpoint version this build continues; defaults to the same major
     * @param checkpoint     whether runs checkpoint, so another replica resumes them
     * @param interrupt      who answers an interrupted run
     */
    public record Serve(String name, String bean, Class<?> input, Class<?> output, String description,
                        @DefaultValue("") String space, @DefaultValue("1m") Duration lease,
                        @DefaultValue("1") int concurrency, @DefaultValue("entry") String session,
                        @DefaultValue("3") int maxAttempts, String version, String compatibleFrom,
                        @DefaultValue("true") boolean checkpoint, @DefaultValue Interrupt interrupt) {
    }

    /**
     * Who answers a served run's interrupt (srad/agentspaces-springai-agent.md §3.5, SAA-H-02, H-06, SAA-A-05).
     *
     * @param desk       the desk asked ({@code #name} or a full card id); empty: the caller answers
     * @param onReject   {@code fail} (a rejection ends the run with {@code AgentFailed}) or {@code resume} (the run
     *                   resumes with {@code false} or the decision, for interrupts that resume with one)
     * @param within     how long the desk has, capped by its {@code decide-within}; unset for the desk's own
     * @param answerFrom who may answer: {@code caller}, {@code desk}, or {@code either}; empty for the default
     *                   ({@code desk} when a desk is named, else {@code caller})
     */
    public record Interrupt(@DefaultValue("") String desk, @DefaultValue("fail") String onReject, Duration within,
                            @DefaultValue("") String answerFrom) {
    }

    /**
     * The checkpoint store's settings (SAA-K-01 to K-09).
     *
     * @param space                the checkpoint space
     * @param lease                an active checkpoint's lease
     * @param interruptedLease     an interrupted run's checkpoint lease when no desk is named
     * @param maxBytes             the largest checkpoint body
     * @param incompatibleAttempts lapses before a run no replica can continue ends with AgentFailed
     * @param allowPlaintext       whether checkpoints may be stored without a group content key (dev-local only)
     * @param loadTimeout          how long an answer waits for its run's interrupt and checkpoint to arrive
     */
    public record Checkpoint(@DefaultValue("checkpoints") String space, @DefaultValue("1h") Duration lease,
                             @DefaultValue("7d") Duration interruptedLease, @DefaultValue("64MB") DataSize maxBytes,
                             @DefaultValue("5") int incompatibleAttempts, @DefaultValue("false") boolean allowPlaintext,
                             @DefaultValue("30s") Duration loadTimeout) {
    }
}
