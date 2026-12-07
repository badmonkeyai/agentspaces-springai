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

import ai.badmonkey.agentspaces.agent.AgentBinder;
import ai.badmonkey.agentspaces.spring.AgentSpacesProperties;
import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.springai.agent.AgentServing;
import ai.badmonkey.agentspaces.springai.agent.FleetAgentServer;
import org.springframework.ai.agent.Agent;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Serves the agents listed under {@code agentspaces.springai.agent.serve[]} once every singleton exists, registers
 * each in the facade's catalogue under its serving name so a flow manifest can place it (SAA-S-08), and stops serving
 * on shutdown. A listed bean that is missing, or is not an {@code Agent}, fails startup naming the key.
 */
public class ServedAgents implements SmartInitializingSingleton, DisposableBean {

    private static final System.Logger LOG = System.getLogger(ServedAgents.class.getName());

    private final ApplicationContext context;
    private final FleetContext fleet;
    private final FleetAgentServer server;
    private final SpringAiAgentProperties properties;
    private final AgentSpacesProperties starter; // null outside a Boot application of the starter
    private final List<AgentBinder.Bound> bound = new ArrayList<>();

    public ServedAgents(ApplicationContext context, FleetContext fleet, FleetAgentServer server,
                        SpringAiAgentProperties properties, AgentSpacesProperties starter) {
        this.context = Objects.requireNonNull(context, "context");
        this.fleet = Objects.requireNonNull(fleet, "fleet");
        this.server = Objects.requireNonNull(server, "server");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.starter = starter;
    }

    /**
     * SAA-K-08: checkpoints hold prompts, tool results and personal data, so outside the {@code dev-local} profile the
     * group must encrypt its content, or the application must say plainly that it accepts plaintext.
     */
    private void requireEncryptedCheckpoints() {
        boolean checkpointing = properties.serve().stream().anyMatch(SpringAiAgentProperties.Serve::checkpoint);
        if (!checkpointing || properties.checkpoint().allowPlaintext()) {
            return;
        }
        if (starter != null) {
            if (ai.badmonkey.agentspaces.api.security.SecurityProfile.fromName(starter.getSecurity().getProfile())
                    == ai.badmonkey.agentspaces.api.security.SecurityProfile.DEV_LOCAL) {
                return;
            }
            boolean keyed = starter.getGroups().stream().anyMatch(g -> fleet.groupName().equals(g.getName())
                    && g.getContentKey() != null && !g.getContentKey().isBlank());
            if (keyed) {
                return;
            }
        }
        throw new IllegalStateException("served agents checkpoint runs into '" + properties.checkpoint().space()
                + "' of group '" + fleet.groupName() + "', which has no content key: set the group's content-key"
                + " (agentspaces.groups[].content-key), run the dev-local security profile, or set"
                + " agentspaces.springai.agent.checkpoint.allow-plaintext=true to store checkpoints unencrypted");
    }

    @Override
    public void afterSingletonsInstantiated() {
        requireEncryptedCheckpoints();
        List<SpringAiAgentProperties.Serve> entries = properties.serve();
        for (int i = 0; i < entries.size(); i++) {
            SpringAiAgentProperties.Serve entry = entries.get(i);
            String key = "agentspaces.springai.agent.serve[" + i + "]";
            if (entry.bean() == null || entry.bean().isBlank()) {
                throw new IllegalStateException(key + ".bean must name an Agent bean");
            }
            if (entry.input() == null || entry.output() == null) {
                throw new IllegalStateException(key + ".input and " + key + ".output must name the entry types");
            }
            if (!context.containsBean(entry.bean())) {
                throw new IllegalStateException(key + ".bean names '" + entry.bean() + "', which is not a bean");
            }
            if (!(context.getBean(entry.bean()) instanceof Agent<?, ?> agent)) {
                throw new IllegalStateException(key + ".bean names '" + entry.bean() + "', which is a "
                        + context.getType(entry.bean()) + ", not a Spring AI Agent Agent");
            }
            String name = entry.name() == null || entry.name().isBlank() ? entry.bean() : entry.name();
            AgentServing serving = new AgentServing(name, entry.description(), entry.input(), entry.output(),
                    entry.space(), entry.lease(), entry.concurrency(), entry.session(), entry.maxAttempts(),
                    entry.version(), entry.compatibleFrom(), entry.checkpoint(),
                    entry.interrupt() == null ? "" : entry.interrupt().desk(),
                    entry.interrupt() == null ? "fail" : entry.interrupt().onReject(),
                    entry.interrupt() == null ? null : entry.interrupt().within(),
                    entry.interrupt() == null ? "" : entry.interrupt().answerFrom());
            fleet.spaces().register(name, server.takesFor(agent, serving));
            bound.add(server.serve(agent, serving));
        }
        if (!bound.isEmpty()) {
            LOG.log(System.Logger.Level.INFO, "serving " + bound.size() + " Spring AI Agent agent(s) in group "
                    + fleet.groupName());
        }
    }

    /** The bindings made at startup. */
    public List<AgentBinder.Bound> bound() {
        return List.copyOf(bound);
    }

    @Override
    public void destroy() {
        bound.forEach(AgentBinder.Bound::close);
        bound.clear();
    }
}
