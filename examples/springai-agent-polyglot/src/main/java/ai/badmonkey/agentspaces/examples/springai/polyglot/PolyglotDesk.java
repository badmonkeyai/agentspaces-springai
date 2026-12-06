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
package ai.badmonkey.agentspaces.examples.springai.polyglot;

import ai.badmonkey.agentspaces.examples.springai.desk.ApprovalsDesk;
import ai.badmonkey.agentspaces.examples.springai.desk.DemoChatModel;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.Disruption;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.Option;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.Rebooking;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.TravelerMessage;
import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import com.embabel.agent.api.annotation.AchievesGoal;
import com.embabel.agent.api.annotation.Action;
import com.embabel.agent.spi.support.springai.SpringAiLlmService;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.SelectionPolicy;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ParameterizedTypeReference;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The disruption desk with every client in one group. One Java process holds a Spring AI Agent graph (the desk) and an
 * Embabel agent (the fare auditor). The desk's {@code options} step asks five carriers in parallel: its own flights,
 * and the {@code rail}, {@code bus}, {@code ferry} and {@code coach} actions that Python, Ruby, TypeScript and Rust
 * peers serve. The cheapest option goes to the Embabel agent's {@code audit} action, over the fleet though it runs in
 * the same process, then to a duty manager's approval, then to booking. Each of those peers also calls the desk, and
 * Embabel's planner reaches it through the bridge's generated fleet agent.
 */
public final class PolyglotDesk {

    /** An option the fare auditor checked. */
    public record Audited(String trip, String carrier, int price, String auditor) {
    }

    /** The group's founding text, shared with the desk example's peers. */
    public static final String FOUNDING = DeskFleet.FOUNDING;
    /** The branches non-Java peers serve: Python, Ruby, TypeScript and Rust. */
    public static final List<String> BRANCHES = List.of("rail", "bus", "ferry", "coach");

    private PolyglotDesk() {
    }

    /** What ran in this process: triages, and the desk's own flight options. */
    public static final class Counts {
        public final AtomicInteger triaged = new AtomicInteger();
        public final AtomicInteger flights = new AtomicInteger();
        public final AtomicInteger audits = new AtomicInteger();
    }

    /**
     * The desk as a Spring AI Agent graph: triage, five carriers in parallel, the cheapest, the Embabel audit, the duty
     * manager's approval, and booking.
     */
    public static Agent<TravelerMessage, Rebooking> desk(ChatClient chat, FleetAgents fleet, Counts counts) {
        Agent<Option, Audited> audit = fleet.agent("audit", Option.class, Audited.class);
        Graph<TravelerMessage, Rebooking> graph = Graph.builder().inputType(TravelerMessage.class)
                .outputType(Rebooking.class).build(g -> {
                    Node<TravelerMessage, Disruption> triage = Node.builder("triage")
                            .inputType(TravelerMessage.class).outputType(Disruption.class).action(message -> {
                                counts.triaged.incrementAndGet();
                                return chat.prompt().user(message.text()).call().entity(Disruption.class);
                            }).build();
                    Node<Disruption, Option> flights = Node.builder("flights").inputType(Disruption.class)
                            .outputType(Option.class).action(d -> {
                                counts.flights.incrementAndGet();
                                return new Option(d.trip(), "own flight AA12", 410);
                            }).build();
                    List<Node<Disruption, Option>> carriers = new java.util.ArrayList<>(List.of(flights));
                    for (String branch : BRANCHES) {
                        carriers.add(AgentNodes.subAgent(branch, fleet.agent(branch, Disruption.class, Option.class)));
                    }
                    Node<Disruption, List<Option>> options = AgentNodes.parallel("options", carriers,
                            SelectionPolicy.all());
                    Node<List<Option>, Option> cheapest = Node.builder("cheapest")
                            .inputType(new ParameterizedTypeReference<List<Option>>() { }).outputType(Option.class)
                            .action(all -> all.stream().min(Comparator.comparingInt(Option::price)).orElseThrow())
                            .build();
                    Node<Option, Audited> audited = AgentNodes.subAgent("audit", audit);
                    Node<Audited, Audited> compliance = AgentNodes.interrupt("compliance", Audited.class,
                            Audited.class, a -> a);
                    Node<Audited, Rebooking> book = Node.builder("book").inputType(Audited.class)
                            .outputType(Rebooking.class)
                            .action(a -> new Rebooking(a.trip(), a.carrier() + ", audited by " + a.auditor(),
                                    a.price(), "booked")).build();
                    g.edge(g.start, triage);
                    g.edge(triage, options);
                    g.edge(options, cheapest);
                    g.edge(cheapest, audited);
                    g.edge(audited, compliance);
                    g.edge(compliance, book);
                    g.edge(book, g.end);
                });
        return GraphAgent.builder(graph).name("polyglot-desk").description("Rebooks disrupted trips").build();
    }

    /** The fare auditor, an Embabel agent: its one map-of-1 action is served on the fleet as {@code audit}. */
    @com.embabel.agent.api.annotation.Agent(name = "fare-auditor", description = "Audits a rebooking's fare")
    public static class FareAuditor {
        private final Counts counts;

        public FareAuditor(Counts counts) {
            this.counts = counts;
        }

        @Action(description = "Checks an option's fare against policy")
        @AchievesGoal(description = "an audited option")
        public Audited audit(Option option) {
            counts.audits.incrementAndGet();
            return new Audited(option.trip(), option.carrier(), option.price(), "embabel fare-auditor");
        }
    }

    /** The one Java process: the Spring AI Agent desk, the Embabel fare auditor and the approvals desk of people. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    public static class PolyglotApp {
        @Bean
        ChatModel chatModel() {
            return new DemoChatModel();
        }

        /** The model Embabel's platform resolves as its default; the fleet plan never calls it. */
        @Bean
        SpringAiLlmService scriptedLlm(ChatModel chatModel) {
            return new SpringAiLlmService("scripted", "demo", chatModel);
        }

        @Bean
        Counts counts() {
            return new Counts();
        }

        @Bean
        FareAuditor fareAuditor(Counts counts) {
            return new FareAuditor(counts);
        }

        @Bean
        ApprovalsDesk approvalsDesk(FleetContext fleet) {
            return new ApprovalsDesk(fleet.group());
        }

        @Bean
        Agent<TravelerMessage, Rebooking> polyglotDesk(ChatClient.Builder chat, FleetAgents fleet, Counts counts) {
            return desk(chat.build(), fleet, counts);
        }
    }

    /**
     * The process's properties: the desk example's node, the Embabel bridge serving its actions in the {@code desk}
     * space and allowing the desk's whole run for a planner's call.
     *
     * @param port the port to listen on
     * @return the properties
     */
    public static Map<String, Object> properties(int port) {
        Map<String, Object> properties = DeskFleet.node(port, 0);
        // A space per plain-take branch (rail shares desk): a plain take claims every entry of its type in its space.
        properties.put("agentspaces.groups[0].spaces[2].name", "bus");
        properties.put("agentspaces.groups[0].spaces[3].name", "ferry");
        properties.put("agentspaces.groups[0].spaces[4].name", "coach");
        properties.put("agentspaces.embabel.action-space", "desk");
        properties.put("agentspaces.embabel.remote-action-timeout-millis", "180000");
        properties.put("agentspaces.embabel.deploy-poll-millis", "250");
        return properties;
    }
}
