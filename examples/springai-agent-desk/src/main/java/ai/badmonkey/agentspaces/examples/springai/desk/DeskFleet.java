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
package ai.badmonkey.agentspaces.examples.springai.desk;

import ai.badmonkey.agentspaces.agent.annotation.AgentSpec;
import ai.badmonkey.agentspaces.agent.annotation.SpaceTake;
import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.springai.agent.FleetAgent;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.SelectionPolicy;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ParameterizedTypeReference;

import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The disruption desk of Spring AI Agent's announcement, on a fleet. A traveller's message goes through four steps:
 *
 * <ol>
 *   <li>{@code triage}: a Spring AI chat call turns the message into a {@link Disruption};</li>
 *   <li>{@code options}: two branches in parallel, our own flights here and the {@code rail} action of another peer
 *       (a Python peer in the test) through a {@link FleetAgent}; the cheaper option wins;</li>
 *   <li>{@code compliance}: the run stops until the {@code approvals} desk of people approves the option;</li>
 *   <li>{@code book}: the approved option becomes a {@link Rebooking}.</li>
 * </ol>
 *
 * <p>The desk is served on every replica from configuration ({@code agentspaces.springai.agent.serve[0]}), so any
 * replica can take a traveller's message, and a replica that dies mid-run leaves its checkpoint for the next one, which
 * continues after the last completed step.
 */
public final class DeskFleet {

    /** A traveller's message to the desk. */
    public record TravelerMessage(String traveler, String text) {
    }

    /** What triage made of the message. */
    public record Disruption(String trip, String cause) {
    }

    /** One way to rebook. */
    public record Option(String trip, String carrier, int price) {
    }

    /** The desk's answer. */
    public record Rebooking(String trip, String carrier, int price, String status) {
    }

    /** The served agent's name: its card action. */
    public static final String SERVING = "disruption-desk";
    /** The group's founding text. */
    public static final String FOUNDING = "springai-agent-desk-example-v1";

    private DeskFleet() {
    }

    /**
     * The desk as a Spring AI Agent graph.
     *
     * @param chat  the chat client triage asks
     * @param fleet the fleet, for the rail action
     * @param probe counts and pauses steps, for the demo and the test
     * @return the agent
     */
    public static Agent<TravelerMessage, Rebooking> desk(ChatClient chat, FleetAgents fleet, DeskProbe probe) {
        Agent<Disruption, Option> rail = fleet.agent("rail", Disruption.class, Option.class);
        Graph<TravelerMessage, Rebooking> graph = Graph.builder().inputType(TravelerMessage.class)
                .outputType(Rebooking.class).build(g -> {
                    Node<TravelerMessage, Disruption> triage = Node.builder("triage")
                            .inputType(TravelerMessage.class).outputType(Disruption.class).action(message -> {
                                probe.triaged.incrementAndGet();
                                return chat.prompt().user(message.text()).call().entity(Disruption.class);
                            }).build();
                    Node<Disruption, Option> flights = Node.builder("flights").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> new Option(d.trip(), "own flight AA12", 410))
                            .build();
                    Node<Disruption, List<Option>> options = AgentNodes.parallel("options",
                            List.of(flights, AgentNodes.subAgent("rail", rail)), SelectionPolicy.all());
                    Node<List<Option>, Option> cheapest = Node.builder("cheapest")
                            .inputType(new ParameterizedTypeReference<List<Option>>() { })
                            .outputType(Option.class).action(all -> {
                                probe.pauseIfAsked();
                                return all.stream().min(Comparator.comparingInt(Option::price)).orElseThrow();
                            }).build();
                    Node<Option, Option> compliance = AgentNodes.interrupt("compliance", Option.class, Option.class,
                            option -> option);
                    Node<Option, Rebooking> book = Node.builder("book").inputType(Option.class)
                            .outputType(Rebooking.class)
                            .action(o -> new Rebooking(o.trip(), o.carrier(), o.price(), "booked")).build();
                    g.edge(g.start, triage);
                    g.edge(triage, options);
                    g.edge(options, cheapest);
                    g.edge(cheapest, compliance);
                    g.edge(compliance, book);
                    g.edge(book, g.end);
                });
        return GraphAgent.builder(graph).name("desk").description("Rebooks disrupted trips").build();
    }

    /** Counts triage runs and can hold the {@code cheapest} step, as a replica that dies mid-run would. */
    public static final class DeskProbe {
        /** How many times triage ran on this replica. */
        public final AtomicInteger triaged = new AtomicInteger();
        /** Counted down when a held step is reached. */
        public final CountDownLatch held = new CountDownLatch(1);
        private volatile boolean hold;

        /** Holds the next {@code cheapest} step until the replica stops. */
        public void holdNextRun() {
            hold = true;
        }

        void pauseIfAsked() {
            if (!hold) {
                return;
            }
            held.countDown();
            try {
                Thread.sleep(Duration.ofMinutes(10));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("the replica stopped mid-run", e);
            }
        }
    }

    /** A replica of the desk: the agent bean, served from configuration. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    public static class ReplicaApp {
        @Bean
        ChatModel chatModel() {
            return new DemoChatModel();
        }

        @Bean
        DeskProbe deskProbe() {
            return new DeskProbe();
        }

        @Bean
        Agent<TravelerMessage, Rebooking> disruptionDesk(ChatClient.Builder chat, FleetAgents fleet,
                                                         DeskProbe probe) {
            return desk(chat.build(), fleet, probe);
        }
    }

    /** The people's desk: an {@code approvals} desk card, answered by a scripted duty manager in the demo. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    public static class ApprovalsApp {
        @Bean
        ApprovalsDesk approvalsDesk(FleetContext fleet) {
            return new ApprovalsDesk(fleet.group());
        }
    }

    /** A caller: the desk through a fleet agent, as any Spring AI Agent graph would call it. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    public static class CallerApp {
    }

    /** A Java stand-in for the Python rail peer, so the demo runs without Python. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    public static class RailApp {
        @Bean
        Rail rail() {
            return new Rail();
        }
    }

    /** The rail action, as the Python peer serves it. */
    @AgentSpec(name = "rail", description = "Rebooks on rail", goals = {"rebook"})
    public static class Rail {
        @SpaceTake(space = "desk")
        public Option rail(Disruption disruption) {
            return new Option(disruption.trip(), "rail ICE 578", 120);
        }
    }

    /**
     * The properties of one node.
     *
     * @param port     the port to listen on
     * @param seedPort a member's port, or 0 for the first node
     * @return the properties
     */
    public static Map<String, Object> node(int port, int seedPort) {
        Map<String, Object> properties = new HashMap<>(Map.of(
                "spring.main.web-application-type", "none",
                "spring.main.banner-mode", "off",
                "agentspaces.security.profile", "dev-local",
                "agentspaces.bind", "127.0.0.1:" + port,
                "agentspaces.groups[0].name", "springai-agent-desk",
                "agentspaces.groups[0].founding", FOUNDING,
                "agentspaces.groups[0].spaces[0].name", "desk",
                "agentspaces.groups[0].spaces[1].name", "checkpoints"));
        if (seedPort > 0) {
            properties.put("agentspaces.groups[0].seeds[0]", "127.0.0.1:" + seedPort);
        }
        return properties;
    }

    /**
     * The properties of a replica that serves the desk, asking the given desk of people.
     *
     * @param port     the port to listen on
     * @param seedPort a member's port
     * @param deskCard the approvals desk's card id
     * @param lease    the take lease: how soon another replica takes over a dead one's run
     * @return the properties
     */
    public static Map<String, Object> replica(int port, int seedPort, String deskCard, Duration lease) {
        Map<String, Object> properties = node(port, seedPort);
        properties.put("agentspaces.springai.agent.serve[0].name", SERVING);
        properties.put("agentspaces.springai.agent.serve[0].bean", "disruptionDesk");
        properties.put("agentspaces.springai.agent.serve[0].input", TravelerMessage.class.getName());
        properties.put("agentspaces.springai.agent.serve[0].output", Rebooking.class.getName());
        properties.put("agentspaces.springai.agent.serve[0].space", "desk");
        properties.put("agentspaces.springai.agent.serve[0].lease", lease.toString());
        properties.put("agentspaces.springai.agent.serve[0].interrupt.desk", deskCard);
        return properties;
    }

    /** Starts one application. */
    public static ConfigurableApplicationContext start(Class<?> app, Map<String, Object> properties) {
        return new SpringApplicationBuilder(app).properties(properties).run();
    }

    /**
     * Runs the demo offline: the desk of people, two replicas, the Java rail stand-in and a caller; one traveller's
     * message, approved by the scripted duty manager.
     *
     * @param args unused
     */
    public static void main(String[] args) throws Exception {
        try (ConfigurableApplicationContext approvals = start(ApprovalsApp.class, node(7951, 0));
             ConfigurableApplicationContext rail = start(RailApp.class, node(7952, 7951))) {
            ApprovalsDesk desk = approvals.getBean(ApprovalsDesk.class);
            try (ConfigurableApplicationContext a = start(ReplicaApp.class,
                         replica(7953, 7951, desk.cardId(), Duration.ofSeconds(20)));
                 ConfigurableApplicationContext b = start(ReplicaApp.class,
                         replica(7954, 7951, desk.cardId(), Duration.ofSeconds(20)));
                 ConfigurableApplicationContext caller = start(CallerApp.class, node(7955, 7951))) {
                FleetAgents agents = caller.getBean(FleetAgents.class);
                DeskCalls.awaitCard(agents, Duration.ofSeconds(30));
                Thread.ofVirtual().start(() -> desk.approveNext(Duration.ofSeconds(60), "duty manager"));
                Rebooking rebooking = agents.agent(SERVING, TravelerMessage.class, Rebooking.class)
                        .result(new TravelerMessage("ana", "My flight LH400 to Frankfurt was cancelled by a storm"))
                        .output();
                System.out.println("\nrebooking: " + rebooking + "\n");
            }
        }
    }
}
