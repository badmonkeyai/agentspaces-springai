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

import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.spring.AgentSpacesProperties;
import ai.badmonkey.agentspaces.springai.agent.CheckpointSettings;
import ai.badmonkey.agentspaces.springai.agent.FleetAgentServer;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import org.springframework.ai.agent.Agent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;

/**
 * Spring AI Agent on the fleet. <b>Experimental.</b> Inert unless Spring AI Agent is on the classpath (SAA-B-03,
 * SAA-Q-AV-01) and {@code agentspaces.springai.agent.enabled} is not {@code false}. With a fleet joined
 * ({@link FleetContext}) it contributes {@link FleetAgents} (any card as an {@code Agent<I, O>}),
 * {@link FleetAgentServer}, the agents listed under {@code serve[]} ({@link ServedAgents}), and the tool parameter-name
 * check. Every bean steps aside for an application's own.
 */
@AutoConfiguration(afterName = "ai.badmonkey.agentspaces.springai.autoconfigure.AgentSpacesSpringAiAutoConfiguration")
@ConditionalOnClass(Agent.class)
@ConditionalOnProperty(prefix = "agentspaces.springai.agent", name = "enabled", havingValue = "true",
        matchIfMissing = true)
@EnableConfigurationProperties({SpringAiAgentProperties.class, FleetRulesProperties.class})
public class SpringAiAgentAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(FleetContext.class)
    public FleetAgents fleetAgents(FleetContext fleet, SpringAiAgentProperties properties) {
        // this process's own served agents and actions are part of the fleet a graph calls (include-own)
        FleetAgents agents = properties.fleetAgent().includeOwn()
                ? FleetAgents.overIncludingOwn(fleet.group(), fleet.peerId())
                : FleetAgents.over(fleet.group(), fleet.peerId());
        return agents.timeout(properties.fleetAgent().timeout());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(FleetContext.class)
    public FleetAgentServer fleetAgentServer(FleetContext fleet, SpringAiAgentProperties properties,
                                             ObjectProvider<org.springframework.ai.session.SessionService> sessions,
                                             org.springframework.core.env.Environment environment,
                                             ObjectProvider<ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails> guardrails,
                                             ObjectProvider<ai.badmonkey.agentspaces.springai.autoconfigure.FleetGuardrailProperties> guardrailProperties,
                                             ObjectProvider<ai.badmonkey.agentspaces.springai.agent.FleetRulesFeature> rules) {
        SpringAiAgentProperties.Checkpoint c = properties.checkpoint();
        FleetAgentServer server = new FleetAgentServer(fleet.group()).checkpoints(new CheckpointSettings(c.space(),
                c.lease(), c.interruptedLease(), c.maxBytes().toBytes(), c.incompatibleAttempts(), c.loadTimeout()));
        // SCU-S-01, S-04: the fleet's guardrails and rules on every served agent's model and tool calls, when on
        guardrails.ifUnique(g -> {
            var p = guardrailProperties.getIfAvailable();
            var feature = new ai.badmonkey.agentspaces.springai.agent.FleetGuardrailFeature(g,
                    p == null || p.screenToolResults(), p != null && p.screenReplies());
            server.feature(() -> feature);
        });
        rules.ifUnique(feature -> server.feature(() -> feature));
        // Session memory (agentspaces.springai.memory.enabled) reaches served agents with session=entry (SAA-M-04).
        boolean feature = org.springframework.util.ClassUtils.isPresent(
                "org.springframework.ai.agent.session.SessionFeature", getClass().getClassLoader());
        long services = sessions.stream().count();
        boolean anyEntrySession = properties.serve().stream()
                .anyMatch(s -> s.session() == null || "entry".equals(s.session()));
        boolean memoryOn = environment.getProperty("agentspaces.springai.memory.enabled", Boolean.class, false);
        if (feature && services == 1) {
            sessions.ifUnique(server::sessions);
        } else if (services > 0) {
            // Say why served agents will run without the session log, rather than leave it to be discovered.
            System.getLogger(SpringAiAgentAutoConfiguration.class.getName()).log(System.Logger.Level.WARNING,
                    feature ? "served agents run without session memory: " + services + " SessionService beans,"
                            + " and none is chosen; leave one"
                            : "served agents run without session memory: session memory is on, and"
                            + " org.springframework.experimental.ai:spring-ai-agent-session is not on the classpath;"
                            + " add it");
        } else if (memoryOn && anyEntrySession) {
            // SRAD §10.17 item 2: session memory is asked for, yet nothing provides it to served agents. An application
            // that never turned memory on is not warned: session=entry is the default.
            System.getLogger(SpringAiAgentAutoConfiguration.class.getName()).log(System.Logger.Level.WARNING,
                    "served agents run without session memory: agentspaces.springai.memory.enabled=true, but no"
                            + " SessionService bean is defined; check the session memory auto-configuration, declare"
                            + " a SessionService bean, or set serve[].session=none");
        }
        return server;
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(FleetContext.class)
    public ServedAgents servedAgents(ApplicationContext context, FleetContext fleet, FleetAgentServer server,
                                     SpringAiAgentProperties properties,
                                     ObjectProvider<AgentSpacesProperties> starter) {
        return new ServedAgents(context, fleet, server, properties, starter.getIfAvailable());
    }

    /** SCU-S-04, S-07: the fleet's rules on served agents' tool calls, when {@code agentspaces.springai.rules.tool-check}. */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(FleetContext.class)
    @ConditionalOnProperty(prefix = "agentspaces.springai.rules", name = "tool-check", havingValue = "true")
    public ai.badmonkey.agentspaces.springai.agent.FleetRulesFeature fleetRulesFeature(FleetContext fleet) {
        return ai.badmonkey.agentspaces.springai.agent.FleetRulesFeature.over(() -> fleet.group().binder().constraintGate());
    }

    @Bean
    @ConditionalOnMissingBean
    public ToolParameterNames toolParameterNames(ApplicationContext context) {
        return new ToolParameterNames(context);
    }

    /**
     * SAA-A-01 to A-06: with the A2A gateway on, every invocable card action whose records this peer holds is a typed
     * A2A skill, and served runs' interrupts, failures and cancels are task states.
     */
    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "ai.badmonkey.agentspaces.a2a.A2aGateway")
    static class A2a {

        @Bean
        public org.springframework.beans.factory.SmartInitializingSingleton servedAgentsOverA2a(
                org.springframework.beans.factory.ObjectProvider<ai.badmonkey.agentspaces.a2a.A2aGateway> gateways,
                org.springframework.beans.factory.ObjectProvider<FleetContext> fleets, ApplicationContext context) {
            return () -> {
                ai.badmonkey.agentspaces.a2a.A2aGateway gateway = gateways.getIfUnique();
                FleetContext fleet = fleets.getIfUnique();
                if (gateway == null || fleet == null) {
                    return;
                }
                ai.badmonkey.agentspaces.agent.AgentSpaces.GroupContext group = fleet.group();
                gateway.actionBinding(new ai.badmonkey.agentspaces.a2a.A2aActionBinding(
                        () -> group.discovery().find(ai.badmonkey.agentspaces.api.ad.AgentCard.class, card -> true),
                        group::space, ai.badmonkey.agentspaces.api.space.Lease.of(java.time.Duration.ofMinutes(10)),
                        context.getClassLoader() == null ? getClass().getClassLoader() : context.getClassLoader(),
                        group.clock()).runProtocol(new ai.badmonkey.agentspaces.springai.agent.A2aServedRuns())
                        .callerPeer(group.identity().peerId().value()));
            };
        }
    }

    /** SAA-O-03: the served agents' counters as Micrometer meters, where the application has a meter registry. */
    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class Meters {

        // Resolved once every singleton exists: a condition on the outer configuration's FleetAgentServer would be
        // judged before that bean is defined.
        @Bean
        public org.springframework.beans.factory.SmartInitializingSingleton servedAgentMeters(
                org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries,
                org.springframework.beans.factory.ObjectProvider<FleetAgentServer> servers) {
            return () -> {
                io.micrometer.core.instrument.MeterRegistry registry = registries.getIfUnique();
                FleetAgentServer server = servers.getIfUnique();
                if (registry == null || server == null) {
                    return;
                }
                counter(registry, server, "agentspaces.agent.runs", "served runs started, resumes included",
                        s -> s.runs());
                counter(registry, server, "agentspaces.agent.resumes", "runs resumed from a checkpoint", s -> s.resumes());
                counter(registry, server, "agentspaces.agent.resumes.across.builds",
                        "resumes of a checkpoint another build wrote", s -> s.resumesAcrossBuilds());
                counter(registry, server, "agentspaces.agent.lapses",
                        "takes let lapse because this build could not continue the run", s -> s.lapses());
                counter(registry, server, "agentspaces.agent.failed", "runs answered with AgentFailed",
                        s -> s.failedAnswers());
                counter(registry, server, "agentspaces.agent.checkpoint.writes", "checkpoints written",
                        s -> s.checkpointWrites());
                counter(registry, server, "agentspaces.agent.checkpoint.bytes", "checkpoint bytes written",
                        s -> s.checkpointBytes());
                counter(registry, server, "agentspaces.agent.checkpoint.untrusted",
                        "checkpoints ignored for an untrusted writer", s -> s.untrustedCheckpoints());
                counter(registry, server, "agentspaces.agent.checkpoint.late",
                        "answers left to lapse because the run's checkpoint had not arrived",
                        s -> s.lateCheckpoints());
                // SCU-C-05: leaves and rejoins of served agents
                io.micrometer.core.instrument.FunctionCounter.builder("agentspaces.agent.leaves", server, FleetAgentServer::leaves)
                        .description("served agents taken out of the fleet").register(registry);
                io.micrometer.core.instrument.FunctionCounter.builder("agentspaces.agent.rejoins", server, FleetAgentServer::rejoins)
                        .description("served agents brought back").register(registry);
            };
        }

        /** SCU-S-08, R-06: guardrail outcomes, rule checks on tool calls, and the rule gate's refusals, as meters. */
        @Bean
        public org.springframework.beans.factory.SmartInitializingSingleton policyMeters(
                org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries,
                org.springframework.beans.factory.ObjectProvider<ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails> guardrails,
                org.springframework.beans.factory.ObjectProvider<ai.badmonkey.agentspaces.springai.agent.FleetRulesFeature> rules) {
            return () -> {
                io.micrometer.core.instrument.MeterRegistry registry = registries.getIfUnique();
                if (registry == null) {
                    return;
                }
                guardrails.ifUnique(g -> {
                    for (String subject : java.util.List.of(ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails.PROMPT,
                            ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails.TOOL_RESULT,
                            ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails.REPLY)) {
                        for (String action : java.util.List.of("pass", "redact", "refuse", "quarantine")) {
                            io.micrometer.core.instrument.FunctionCounter.builder("agentspaces.agent.guardrail", g,
                                            x -> x.outcomes().getOrDefault(subject + "/" + action, 0L))
                                    .tag("subject", subject).tag("action", action)
                                    .description("texts screened by the fleet's guardrails, by outcome").register(registry);
                        }
                    }
                });
                rules.ifUnique(r -> {
                    io.micrometer.core.instrument.FunctionCounter.builder("agentspaces.agent.rules.tool.checks", r,
                            ai.badmonkey.agentspaces.springai.agent.FleetRulesFeature::checked)
                            .description("tool calls dry-checked against the rules").register(registry);
                    for (String kind : java.util.List.of("rule", "approval-required", "approval-mismatch", "approval-used",
                            "rule-book-missing", "rule-error")) {
                        io.micrometer.core.instrument.FunctionCounter.builder("agentspaces.agent.rules.tool.refused", r,
                                        x -> x.refused().getOrDefault(kind, 0L))
                                .tag("kind", kind).description("tool calls the rules refused before they ran").register(registry);
                    }
                });
            };
        }

        /**
         * SCU-R-06: the rule gate's refusals by book and kind. The starter attaches gates when the lifecycle starts, after
         * singletons are made, so this listens for the started application.
         */
        @Bean
        public org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationStartedEvent> ruleGateMeters(
                org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries,
                org.springframework.beans.factory.ObjectProvider<ai.badmonkey.agentspaces.spring.ConstraintGates> gates,
                org.springframework.beans.factory.ObjectProvider<FleetContext> fleets) {
            return event -> {
                io.micrometer.core.instrument.MeterRegistry registry = registries.getIfUnique();
                FleetContext fleet = fleets.getIfUnique();
                ai.badmonkey.agentspaces.spring.ConstraintGates g = gates.getIfUnique();
                if (registry != null && fleet != null && g != null && g.gate(fleet.groupName()) != null) {
                    g.gate(fleet.groupName()).onRefusal((book, d) -> registry.counter("agentspaces.rules.refusals",
                            "book", book, "kind", d.kind()).increment());
                }
            };
        }

        private static void counter(io.micrometer.core.instrument.MeterRegistry registry, FleetAgentServer server,
                                    String name, String description,
                                    java.util.function.ToLongFunction<FleetAgentServer.Stats> value) {
            io.micrometer.core.instrument.FunctionCounter.builder(name, server, s -> value.applyAsLong(s.stats()))
                    .description(description).register(registry);
        }
    }
}
