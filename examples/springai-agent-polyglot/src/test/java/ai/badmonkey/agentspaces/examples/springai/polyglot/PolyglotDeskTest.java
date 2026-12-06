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

import ai.badmonkey.agentspaces.embabel.EmbabelRemoteActions;
import ai.badmonkey.agentspaces.examples.springai.desk.ApprovalsDesk;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.Rebooking;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.TravelerMessage;
import ai.badmonkey.agentspaces.examples.springai.polyglot.PolyglotDesk.Counts;
import ai.badmonkey.agentspaces.springai.agent.AgentServing;
import ai.badmonkey.agentspaces.springai.agent.FleetAgentServer;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import com.embabel.agent.api.invocation.AgentInvocation;
import com.embabel.agent.core.AgentPlatform;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.Agent;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Every client in one group, around one Spring AI Agent desk and one Embabel agent in the same Java process
 * (srad/agentspaces-springai-agent.md §10.11): Python, Ruby, TypeScript and Rust peers each serve a branch of the
 * desk's {@code options} step and each call the desk; a Java fleet agent and Embabel's planner call it too. Each run
 * asks all five carriers, picks the Rust coach (the cheapest), has the Embabel agent audit it over the fleet, waits for
 * the duty manager, and books. Every peer's input carries its reply and caller-peer tags.
 *
 * <p>Needs Python ({@code $PYTHON}, else {@code /tmp/aspace-venv4/bin/python}), Ruby 3.3+ ({@code $RUBY}, else
 * Homebrew's), Node with {@code agentspaces-typescript} built, and {@code agentspaces-rust}'s {@code desk-peer} built
 * ({@code cargo build -p desk-peer}). A missing one skips the test, unless {@code -Dpolyglot.required=true}.
 */
class PolyglotDeskTest {

    private static final Path WORKSPACE = Path.of("").toAbsolutePath().getParent().getParent().getParent();
    private static final String PYTHON = System.getenv().getOrDefault("PYTHON", "/tmp/aspace-venv4/bin/python");
    private static final String RUBY = System.getenv().getOrDefault("RUBY", "/opt/homebrew/opt/ruby/bin/ruby");
    private static final Path RAIL_PY = Path.of("..", "springai-agent-desk", "python", "rail_peer.py");
    private static final Path BUS_RB = Path.of("peers", "desk_peer.rb");
    private static final Path FERRY_JS = WORKSPACE.resolve("agentspaces-typescript/build/demo/desk-peer.js");
    private static final Path COACH_RS = WORKSPACE.resolve("agentspaces-rust/target/debug/desk-peer");
    /** The cheapest carrier, the Rust coach, audited by the Embabel agent. */
    private static final String BOOKED = "coach (Rust) X1, audited by embabel fare-auditor";

    private final List<Peer> peers = new ArrayList<>();

    /** One non-Java peer process and what it printed. */
    private record Peer(String language, Process process, Writer stdin, List<String> lines,
                        BlockingQueue<String> events) {
        long served(String trip) {
            return lines.stream().filter(l -> l.contains("\"served\":\"" + trip + "\"")).count();
        }
    }

    @AfterEach
    void stopPeers() throws Exception {
        for (Peer peer : peers) {
            try {
                peer.stdin().write("quit\n");
                peer.stdin().flush();
            } catch (IOException e) {
                // already gone
            }
            peer.process().waitFor(5, TimeUnit.SECONDS);
            peer.process().destroyForcibly();
        }
    }

    @Test
    @Timeout(420)
    void everyClientServesAndCallsTheDeskBesideAnEmbabelAgentInOneProcess() throws Exception {
        requirePrerequisites();
        int port = freePort();
        // Two replicas of the one application (two peers): each holds the Spring AI Agent desk and the Embabel fare
        // auditor. The second lets Embabel's planner reach the desk, since the bridge leaves out its own peer's cards.
        try (ConfigurableApplicationContext app = start(PolyglotDesk.properties(port));
             ConfigurableApplicationContext replica = start(seeded(PolyglotDesk.properties(freePort()), port))) {
            ApprovalsDesk approvals = app.getBean(ApprovalsDesk.class);
            try (AutoCloseable servingA = serve(app, approvals.cardId());
                 AutoCloseable servingB = serve(replica, approvals.cardId())) {
                Thread approver = Thread.ofVirtual().name("duty-manager").start(() -> {
                    while (!Thread.currentThread().isInterrupted()) {
                        approvals.approveNext(Duration.ofSeconds(1), "duty manager");
                    }
                });
                try {
                    run(app, replica, port);
                } finally {
                    approver.interrupt();
                }
            }
        }
    }

    private static ConfigurableApplicationContext start(Map<String, Object> properties) {
        return new SpringApplicationBuilder(PolyglotDesk.PolyglotApp.class).properties(properties)
                // Embabel's own default-llm outranks the builder's properties; an argument outranks both.
                .run("--embabel.models.default-llm=scripted");
    }

    private static Map<String, Object> seeded(Map<String, Object> properties, int seedPort) {
        properties.put("agentspaces.groups[0].seeds[0]", "127.0.0.1:" + seedPort);
        return properties;
    }

    /** Serves the replica's desk, asking the first replica's approvals desk. */
    private static AutoCloseable serve(ConfigurableApplicationContext app, String approvalsCard) {
        @SuppressWarnings("unchecked")
        Agent<TravelerMessage, Rebooking> desk = app.getBean("polyglotDesk", Agent.class);
        return app.getBean(FleetAgentServer.class).serve(desk,
                AgentServing.of(DeskFleet.SERVING, TravelerMessage.class, Rebooking.class).withSpace("desk")
                        .withLease(Duration.ofSeconds(30)).withInterruptDesk(approvalsCard, null));
    }

    private void run(ConfigurableApplicationContext app, ConfigurableApplicationContext replica, int port)
            throws Exception {
        String seed = "127.0.0.1";
        String founding = PolyglotDesk.FOUNDING;
        Peer python = start("python", List.of(PYTHON, RAIL_PY.toString(), seed, String.valueOf(port), founding),
                Map.of());
        Peer ruby = start("ruby", List.of(RUBY, BUS_RB.toString(), seed + ":" + port, founding), Map.of());
        Peer typescript = start("typescript", List.of("node", FERRY_JS.toString(), seed, String.valueOf(port),
                founding), Map.of());
        Path home = Files.createTempDirectory("desk-peer-home");
        Peer rust = start("rust", List.of(COACH_RS.toString()), Map.of("ASPACE_SEEDS", "tcp://" + seed + ":" + port,
                "ASPACE_GROUP", founding, "ASPACE_SPACES", "coach,desk", "HOME", home.toString()));
        for (Peer peer : peers) {
            await(peer, l -> l.contains("\"ready\":true"), Duration.ofSeconds(90));
        }

        // Every branch, the Embabel audit and the desk are on the fleet's cards.
        FleetAgents agents = app.getBean(FleetAgents.class);
        Counts counts = app.getBean(Counts.class);
        Counts replicaCounts = replica.getBean(Counts.class);
        awaitTrue(() -> List.of("rail", "bus", "ferry", "coach", "audit", DeskFleet.SERVING).stream()
                .allMatch(name -> hasAction(app, name)), Duration.ofSeconds(90),
                () -> "every action on the cards; present: " + actionNames(app));

        // A Java fleet agent calls the desk: five carriers asked, the Rust coach is cheapest, Embabel audits it.
        Rebooking java = agents.timeout(Duration.ofMinutes(3))
                .agent(DeskFleet.SERVING, TravelerMessage.class, Rebooking.class)
                .result(new TravelerMessage("jv", "Flight JV606 to Oslo was cancelled by a storm")).output();
        assertThat(java).isEqualTo(new Rebooking("JV606", BOOKED, 88, "booked"));

        // Embabel's planner, in the same process, reaches the desk through the bridge's generated fleet agent. Its call
        // runs beside the peers': the core's remote actions tag their calls, and every worker carries the tag back
        // (SPEC §10.6, v0.1.39), so concurrent callers whose records share no fields keep their own answers.
        AgentPlatform platform = app.getBean(AgentPlatform.class);
        EmbabelRemoteActions bridge = app.getBean(EmbabelRemoteActions.class);
        awaitTrue(() -> bridge.actions().available().stream()
                        .anyMatch(a -> a.outputType() == Rebooking.class), Duration.ofSeconds(60),
                () -> "the desk among the bridge's actions; it has " + bridge.actions().available().stream()
                        .map(a -> a.name() + "->" + a.outputType().getSimpleName()).toList());
        awaitTrue(() -> platform.agents().stream().anyMatch(a -> a.getName().equals(bridge.agentName())
                        && a.getActions().stream().anyMatch(x -> x.getName().contains("disruption"))),
                Duration.ofSeconds(60), () -> "the desk on the bridge's Embabel agent; agents "
                        + platform.agents().stream().map(a -> a.getName() + a.getActions().stream()
                                .map(x -> x.getName()).toList()).toList());
        CompletableFuture<Rebooking> planned = CompletableFuture
                .supplyAsync(() -> AgentInvocation.create(platform, Rebooking.class)
                        .invoke(new TravelerMessage("em", "Flight EM505 to Rome was cancelled by a storm")));

        // Each peer calls the desk at once, as any card action, carrying its reply and caller-peer tags.
        Map<Peer, String> trips = new LinkedHashMap<>();
        trips.put(python, "PY101");
        trips.put(ruby, "RB202");
        trips.put(typescript, "TS303");
        trips.put(rust, "RS404");
        for (Map.Entry<Peer, String> call : trips.entrySet()) {
            call.getKey().stdin().write("call " + call.getValue() + " Flight " + call.getValue()
                    + " was cancelled by a strike\n");
            call.getKey().stdin().flush();
        }
        for (Map.Entry<Peer, String> call : trips.entrySet()) {
            String answer = await(call.getKey(), l -> l.contains("\"rebooking\"") || l.contains("\"error\""),
                    Duration.ofMinutes(3));
            assertThat(answer).as(call.getKey().language() + "'s call").contains("\"trip\":\"" + call.getValue() + "\"")
                    .contains("audited by embabel fare-auditor").contains("\"status\":\"booked\"");
        }
        assertThat(planned.get(3, TimeUnit.MINUTES)).isEqualTo(new Rebooking("EM505", BOOKED, 88, "booked"));

        // Every run asked every carrier once, and ran triage, flights and the audit once, all here.
        List<String> all = List.of("JV606", "PY101", "RB202", "TS303", "RS404", "EM505");
        for (Peer peer : peers) {
            for (String trip : all) {
                assertThat(peer.served(trip)).as(peer.language() + " served " + trip).isEqualTo(1);
            }
        }
        assertThat(counts.triaged.get() + replicaCounts.triaged.get()).as("triages").isEqualTo(all.size());
        assertThat(counts.flights.get() + replicaCounts.flights.get()).as("flight options").isEqualTo(all.size());
        assertThat(counts.audits.get() + replicaCounts.audits.get()).as("Embabel audits").isEqualTo(all.size());
    }

    private static List<String> actionNames(ConfigurableApplicationContext app) {
        return app.getBean(ai.badmonkey.agentspaces.springai.FleetContext.class).group().discovery()
                .find(ai.badmonkey.agentspaces.api.ad.AgentCard.class, c -> true).stream()
                .flatMap(c -> c.actions() == null ? java.util.stream.Stream.of(c.agent().localName() + ":none")
                        : c.actions().stream().map(a -> c.agent().localName() + ":" + a.name() + "/" + a.kind()))
                .toList();
    }

    private static boolean hasAction(ConfigurableApplicationContext app, String name) {
        return app.getBean(ai.badmonkey.agentspaces.springai.FleetContext.class).group().discovery()
                .find(ai.badmonkey.agentspaces.api.ad.AgentCard.class, c -> c.actions() != null
                        && c.actions().stream().anyMatch(a -> a.name().equals(name))).size() > 0;
    }

    private Peer start(String language, List<String> command, Map<String, String> env) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeIf(k -> k.startsWith("ASPACE_"));
        builder.environment().putAll(env);
        Process process = builder.start();
        List<String> lines = new CopyOnWriteArrayList<>();
        BlockingQueue<String> events = new LinkedBlockingQueue<>();
        Thread.ofVirtual().name(language + "-peer").start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    System.out.println("  [" + language + "] " + line);
                    lines.add(line);
                    events.add(line);
                }
            } catch (IOException e) {
                // the process ended
            }
        });
        Peer peer = new Peer(language, process,
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8), lines, events);
        peers.add(peer);
        return peer;
    }

    private static String await(Peer peer, java.util.function.Predicate<String> wanted, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            String line = peer.events().poll(200, TimeUnit.MILLISECONDS);
            if (line != null && wanted.test(line)) {
                return line;
            }
        }
        throw new AssertionError("the " + peer.language() + " peer did not answer within " + timeout + "; it said "
                + peer.lines());
    }

    private static void awaitTrue(BooleanSupplier condition, Duration timeout, String what)
            throws InterruptedException {
        awaitTrue(condition, timeout, () -> what);
    }

    private static void awaitTrue(BooleanSupplier condition, Duration timeout,
                                  java.util.function.Supplier<String> what) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(what.get() + ": not within " + timeout);
            }
            Thread.sleep(200);
        }
    }

    private static void requirePrerequisites() {
        boolean required = Boolean.getBoolean("polyglot.required");
        Map<String, Boolean> present = new LinkedHashMap<>();
        present.put("python at " + PYTHON, Files.isExecutable(Path.of(PYTHON)) && Files.exists(RAIL_PY));
        present.put("ruby at " + RUBY, Files.isExecutable(Path.of(RUBY)) && Files.exists(BUS_RB));
        present.put("agentspaces-typescript built (" + FERRY_JS + ")", Files.exists(FERRY_JS));
        present.put("agentspaces-rust desk-peer built (" + COACH_RS + ")", Files.isExecutable(COACH_RS));
        for (Map.Entry<String, Boolean> p : present.entrySet()) {
            if (required) {
                assertThat(p.getValue()).as(p.getKey()).isTrue();
            } else {
                assumeTrue(p.getValue(), p.getKey() + " is missing");
            }
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
