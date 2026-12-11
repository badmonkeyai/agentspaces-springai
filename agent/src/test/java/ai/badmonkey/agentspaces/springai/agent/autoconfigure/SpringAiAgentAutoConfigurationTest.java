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

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.ad.CardAction;
import ai.badmonkey.agentspaces.api.spi.Authorizer;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.springai.agent.FleetAgentServer;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.InstantSource;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** SAA-B-03, SAA-Q-AV-01 and SAA-S-04: inert without Spring AI Agent; with a fleet, the beans and the served agents. */
class SpringAiAgentAutoConfigurationTest {

    public record Disruption(String trip) {
    }

    public record Option(String trip, String carrier) {
    }

    private final PeerIdentity identity = PeerIdentity.generate();
    private final LocalSpace desk = LocalSpace.builder("desk", identity.agent("host")).build();
    private final LocalSpace checkpoints = LocalSpace.builder("checkpoints", identity.agent("host")).build();
    private final AgentSpaces spaces = new AgentSpaces(identity, InstantSource.system());

    {
        spaces.register("g", GroupId.of("zAuto"), null, null).space("desk", desk).space("checkpoints", checkpoints);
    }

    private final FleetContext fleet = new FleetContext(spaces, "g", identity, (peer, op, scope) -> true);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SpringAiAgentAutoConfiguration.class));

    @AfterEach
    void tearDown() {
        spaces.close();
        desk.close();
        checkpoints.close();
    }

    private static Agent<Disruption, Option> rail() {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Option> n = Node.builder("rail").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> new Option(d.trip(), "rail")).build();
                    g.edge(g.start, n);
                    g.edge(n, g.end);
                });
        return GraphAgent.builder(graph).name("rail").description("Finds rail options").build();
    }

    @Test
    void bindsItsPropertiesWhenSpringAiAgentIsPresent() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(SpringAiAgentProperties.class);
            assertThat(context.getBean(SpringAiAgentProperties.class).enabled()).isTrue();
            assertThat(context.getBean(SpringAiAgentProperties.class).serve()).isEmpty();
            assertThat(context).doesNotHaveBean(FleetAgents.class); // no fleet joined
        });
    }

    @Test
    void contributesNothingWithoutSpringAiAgent() {
        runner.withClassLoader(new FilteredClassLoader(Agent.class)).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(SpringAiAgentProperties.class);
        });
    }

    @Test
    void contributesNothingWhenSwitchedOff() {
        runner.withPropertyValues("agentspaces.springai.agent.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(SpringAiAgentProperties.class);
        });
    }

    @Test
    void withAFleetItServesTheListedAgentsAndRegistersThemForFlows() {
        runner.withBean(FleetContext.class, () -> fleet)
                .withBean("railAgent", Agent.class, SpringAiAgentAutoConfigurationTest::rail)
                .withPropertyValues(
                        "agentspaces.springai.agent.fleet-agent.timeout=30s",
                        "agentspaces.springai.agent.checkpoint.allow-plaintext=true",
                        "agentspaces.springai.agent.serve[0].name=rail-desk",
                        "agentspaces.springai.agent.serve[0].bean=railAgent",
                        "agentspaces.springai.agent.serve[0].input=" + Disruption.class.getName(),
                        "agentspaces.springai.agent.serve[0].output=" + Option.class.getName(),
                        "agentspaces.springai.agent.serve[0].space=desk",
                        "agentspaces.springai.agent.serve[0].version=2.3.1",
                        "agentspaces.springai.agent.serve[0].interrupt.desk=#duty-managers",
                        "agentspaces.springai.agent.serve[0].interrupt.on-reject=resume",
                        "agentspaces.springai.agent.serve[0].interrupt.within=2h",
                        "agentspaces.springai.agent.serve[0].interrupt.answer-from=either")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(FleetAgents.class).hasSingleBean(FleetAgentServer.class);
                    SpringAiAgentProperties.Interrupt interrupt = context.getBean(SpringAiAgentProperties.class)
                            .serve().get(0).interrupt();
                    assertThat(interrupt.desk()).isEqualTo("#duty-managers");
                    assertThat(interrupt.onReject()).isEqualTo("resume");
                    assertThat(interrupt.within()).isEqualTo(java.time.Duration.ofHours(2));
                    assertThat(interrupt.answerFrom()).isEqualTo("either");
                    ServedAgents served = context.getBean(ServedAgents.class);
                    assertThat(served.bound()).singleElement().satisfies(b -> {
                        assertThat(b.agentId().localName()).isEqualTo("rail-desk");
                        CardAction action = b.card().actions().get(0);
                        assertThat(action.kind()).isEqualTo(CardAction.EMBABEL_ACTION);
                        assertThat(action.space()).isEqualTo("desk");
                        assertThat(b.card().costHints()).containsEntry("agent.version", "2.3.1")
                                .containsEntry("agent.compatible-from", "2.0.0");
                    });
                    assertThat(spaces.catalogue().lookup("rail-desk")).isPresent();
                });
    }

    @Test
    void withAMeterRegistryTheServedAgentsCountersAreMeters() {
        runner.withBean(FleetContext.class, () -> fleet)
                .withBean(io.micrometer.core.instrument.MeterRegistry.class,
                        io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var meters = context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                    assertThat(meters.find("agentspaces.agent.runs").functionCounter()).isNotNull();
                    assertThat(meters.find("agentspaces.agent.lapses").functionCounter()).isNotNull();
                    assertThat(meters.find("agentspaces.agent.checkpoint.writes").functionCounter()).isNotNull();
                });
    }

    /** SCU-S-04, S-07, S-08: the rules feature by property, and the policy hooks' counters as meters. */
    @Test
    void theRulesFeatureComesByPropertyAndThePolicyCountersAreMeters() {
        runner.withBean(FleetContext.class, () -> fleet)
                .withBean(io.micrometer.core.instrument.MeterRegistry.class,
                        io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
                .withBean(ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails.class,
                        () -> ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails.builtin("prompt-injection"))
                .withPropertyValues("agentspaces.springai.rules.tool-check=true")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ai.badmonkey.agentspaces.springai.agent.FleetRulesFeature.class);
                    var meters = context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                    assertThat(meters.find("agentspaces.agent.guardrail").tag("subject", "prompt").tag("action", "refuse")
                            .functionCounter()).isNotNull();
                    assertThat(meters.find("agentspaces.agent.rules.tool.refused").tag("kind", "approval-mismatch")
                            .functionCounter()).isNotNull();
                    assertThat(meters.find("agentspaces.agent.leaves").functionCounter()).isNotNull();
                });
        runner.withBean(FleetContext.class, () -> fleet).run(context ->
                assertThat(context).doesNotHaveBean(ai.badmonkey.agentspaces.springai.agent.FleetRulesFeature.class));
    }

    /** The warnings {@code SpringAiAgentAutoConfiguration} logs while {@code body} runs. */
    private static List<String> warningsDuring(Runnable body) {
        List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Logger log = java.util.logging.Logger.getLogger(SpringAiAgentAutoConfiguration.class.getName());
        java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                if (record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        log.addHandler(capture);
        try {
            body.run();
        } finally {
            log.removeHandler(capture);
        }
        return warnings;
    }

    private ApplicationContextRunner servingRailDesk() {
        return runner.withBean(FleetContext.class, () -> fleet)
                .withBean("railAgent", Agent.class, SpringAiAgentAutoConfigurationTest::rail)
                .withPropertyValues(
                        "agentspaces.springai.agent.checkpoint.allow-plaintext=true",
                        "agentspaces.springai.agent.serve[0].name=rail-desk",
                        "agentspaces.springai.agent.serve[0].bean=railAgent",
                        "agentspaces.springai.agent.serve[0].input=" + Disruption.class.getName(),
                        "agentspaces.springai.agent.serve[0].output=" + Option.class.getName(),
                        "agentspaces.springai.agent.serve[0].space=desk");
    }

    @Test
    void sessionMemoryTurnedOnWithNoSessionServiceIsWarnedAbout() {
        List<String> warnings = warningsDuring(() -> servingRailDesk()
                .withPropertyValues("agentspaces.springai.memory.enabled=true")
                .run(context -> assertThat(context).hasNotFailed()));
        assertThat(warnings).anySatisfy(w -> assertThat(w).contains("memory.enabled=true")
                .contains("no SessionService bean"));
    }

    @Test
    void servedAgentsWithoutSessionMemoryAreNotWarnedAboutIt() {
        // session=entry is the default, so an application that never turned memory on hears nothing
        List<String> warnings = warningsDuring(() -> servingRailDesk()
                .run(context -> assertThat(context).hasNotFailed()));
        assertThat(warnings).noneSatisfy(w -> assertThat(w).contains("session memory"));
    }

    @Test
    void checkpointsWithoutAContentKeyFailStartupUnlessPlaintextIsAllowed() {
        // SAA-K-08: no starter properties here, so no content key and no dev-local profile can be shown.
        runner.withBean(FleetContext.class, () -> fleet)
                .withBean("railAgent", Agent.class, SpringAiAgentAutoConfigurationTest::rail)
                .withPropertyValues(
                        "agentspaces.springai.agent.serve[0].bean=railAgent",
                        "agentspaces.springai.agent.serve[0].input=" + Disruption.class.getName(),
                        "agentspaces.springai.agent.serve[0].output=" + Option.class.getName())
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(
                            context.getStartupFailure()))
                            .hasMessageContaining("content key")
                            .hasMessageContaining("agentspaces.springai.agent.checkpoint.allow-plaintext");
                });
        runner.withBean(FleetContext.class, () -> fleet)
                .withBean("railAgent", Agent.class, SpringAiAgentAutoConfigurationTest::rail)
                .withPropertyValues(
                        "agentspaces.springai.agent.serve[0].bean=railAgent",
                        "agentspaces.springai.agent.serve[0].input=" + Disruption.class.getName(),
                        "agentspaces.springai.agent.serve[0].output=" + Option.class.getName(),
                        "agentspaces.springai.agent.serve[0].space=desk",
                        "agentspaces.springai.agent.serve[0].checkpoint=false")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void aServeEntryNamingNoAgentBeanFailsStartupNamingTheKey() {
        runner.withBean(FleetContext.class, () -> fleet)
                .withPropertyValues(
                        "agentspaces.springai.agent.checkpoint.allow-plaintext=true",
                        "agentspaces.springai.agent.serve[0].bean=missing",
                        "agentspaces.springai.agent.serve[0].input=" + Disruption.class.getName(),
                        "agentspaces.springai.agent.serve[0].output=" + Option.class.getName())
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(
                            context.getStartupFailure()))
                            .hasMessageContaining("agentspaces.springai.agent.serve[0].bean")
                            .hasMessageContaining("missing");
                });
    }
}
