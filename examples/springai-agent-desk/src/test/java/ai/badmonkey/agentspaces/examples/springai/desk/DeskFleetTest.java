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

import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocation;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.DeskProbe;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.Rebooking;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.TravelerMessage;
import ai.badmonkey.agentspaces.measure.Measure;
import ai.badmonkey.agentspaces.springai.agent.FleetAgent;
import ai.badmonkey.agentspaces.springai.agent.FleetAgentServer;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The desk example's acceptance test (srad/agentspaces-springai-agent.md §7.3, SAA-D-02, SAA-Q-INT-01), scenarios 1
 * to 5 in order, on the demo model: the desk asks the Python peer's rail action from its graph; it is served from
 * configuration; a replica dies after the options step and another continues without triaging again; a duty manager
 * approves each rebooking; and the Python peer calls the desk itself. The resume's latency goes to the measurements
 * store. Needs the Python client ({@code $PYTHON} or {@code /tmp/aspace-venv4/bin/python}).
 */
class DeskFleetTest {

    private static final String PYTHON = System.getenv().getOrDefault("PYTHON", "/tmp/aspace-venv4/bin/python");
    private static final Duration LEASE = Duration.ofSeconds(5);

    private final List<String> pythonLines = new CopyOnWriteArrayList<>();
    private final BlockingQueue<String> pythonEvents = new LinkedBlockingQueue<>();

    @Test
    @Timeout(300)
    void theDeskRunsAcrossTheFleet() throws Exception {
        assumeTrue(pythonAvailable(), "the Python client is unavailable at " + PYTHON);
        int seed = freePort();
        try (ConfigurableApplicationContext approvals = DeskFleet.start(DeskFleet.ApprovalsApp.class,
                DeskFleet.node(seed, 0))) {
            ApprovalsDesk desk = approvals.getBean(ApprovalsDesk.class);
            Process python = startPython(seed);
            try (Writer toPython = new OutputStreamWriter(python.getOutputStream(), StandardCharsets.UTF_8)) {
                awaitPython(line -> line.contains("\"ready\":true"), Duration.ofSeconds(60));
                ConfigurableApplicationContext a = DeskFleet.start(DeskFleet.ReplicaApp.class,
                        DeskFleet.replica(freePort(), seed, desk.cardId(), LEASE));
                try (ConfigurableApplicationContext caller = DeskFleet.start(DeskFleet.CallerApp.class,
                        DeskFleet.node(freePort(), seed))) {
                    FleetAgents agents = caller.getBean(FleetAgents.class);
                    DeskCalls.awaitCard(agents, Duration.ofSeconds(60));
                    FleetAgent<TravelerMessage, Rebooking> deskAgent = agents.agent(DeskFleet.SERVING,
                            TravelerMessage.class, Rebooking.class);

                    // Scenarios 1, 2 and 4: options asks the Python rail peer; the cheaper rail wins; the duty
                    // manager approves; the caller's fleet agent waits, as only the desk may answer.
                    CompletableFuture<Rebooking> first = call(deskAgent,
                            new TravelerMessage("ana", "My flight LH400 to Frankfurt was cancelled by a storm"));
                    TakenEntry<AssetInvocation> ask = desk.nextAsk(Duration.ofSeconds(60)).orElseThrow();
                    assertThat(ask.entry().params().get("question")).contains("LH400").contains("rail ICE 578");
                    assertThat(first).isNotDone();
                    desk.decide(ask, "approved", "duty manager", "within policy");
                    assertThat(first.get(60, TimeUnit.SECONDS))
                            .isEqualTo(new Rebooking("LH400", "rail ICE 578", 120, "booked"));
                    assertThat(served("LH400")).isEqualTo(1);

                    // Scenario 3: replica A dies after the options step; replica B continues after it.
                    DeskProbe probeA = a.getBean(DeskProbe.class);
                    probeA.holdNextRun();
                    CompletableFuture<Rebooking> second = call(deskAgent,
                            new TravelerMessage("ben", "Flight BA117 to London cancelled by a strike"));
                    assertThat(probeA.held.await(60, TimeUnit.SECONDS)).as("A reached the held step").isTrue();
                    try (ConfigurableApplicationContext b = DeskFleet.start(DeskFleet.ReplicaApp.class,
                            DeskFleet.replica(freePort(), seed, desk.cardId(), LEASE))) {
                        a.close(); // the replica dies mid-run
                        FleetAgentServer onB = b.getBean(FleetAgentServer.class);
                        Measure.await("springai-agent.desk.resume", Duration.ofSeconds(120),
                                () -> onB.stats().resumes() >= 1);
                        TakenEntry<AssetInvocation> secondAsk = desk.nextAsk(Duration.ofSeconds(60)).orElseThrow();
                        assertThat(secondAsk.entry().params().get("question")).contains("BA117");
                        desk.decide(secondAsk, "approved", "duty manager", "within policy");
                        assertThat(second.get(60, TimeUnit.SECONDS))
                                .isEqualTo(new Rebooking("BA117", "rail ICE 578", 120, "booked"));
                        assertThat(b.getBean(DeskProbe.class).triaged.get()).as("B did not triage again").isZero();
                        assertThat(served("BA117")).as("the options step did not run again").isEqualTo(1);

                        // Scenario 5: the Python peer calls the desk, as any client would.
                        toPython.write("call LH900 My flight LH900 to Munich was cancelled by a storm\n");
                        toPython.flush();
                        TakenEntry<AssetInvocation> thirdAsk = desk.nextAsk(Duration.ofSeconds(60)).orElseThrow();
                        desk.decide(thirdAsk, "approved", "duty manager", "within policy");
                        String answer = awaitPython(line -> line.contains("\"rebooking\"") || line.contains("\"error\""),
                                Duration.ofSeconds(120));
                        assertThat(answer).contains("\"trip\":\"LH900\"").contains("\"status\":\"booked\"");
                    }
                } finally {
                    if (a.isActive()) {
                        a.close();
                    }
                }
                toPython.write("quit\n");
                toPython.flush();
            } finally {
                python.waitFor(10, TimeUnit.SECONDS);
                python.destroyForcibly();
            }
        }
    }

    private static CompletableFuture<Rebooking> call(FleetAgent<TravelerMessage, Rebooking> agent,
                                                    TravelerMessage message) {
        CompletableFuture<Rebooking> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(agent.result(message).output());
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    private long served(String trip) {
        return pythonLines.stream().filter(l -> l.contains("\"served\":\"" + trip + "\"")).count();
    }

    private Process startPython(int seed) throws IOException {
        Process python = new ProcessBuilder(PYTHON, Path.of("python", "rail_peer.py").toString(), "127.0.0.1",
                String.valueOf(seed), DeskFleet.FOUNDING).redirectErrorStream(true).start();
        Thread.ofVirtual().name("python-rail").start(() -> {
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(python.getInputStream(),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    System.out.println("  [python] " + line);
                    pythonLines.add(line);
                    pythonEvents.add(line);
                }
            } catch (IOException e) {
                // the process ended
            }
        });
        return python;
    }

    private String awaitPython(Predicate<String> wanted, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            String line = pythonEvents.poll(200, TimeUnit.MILLISECONDS);
            if (line != null && wanted.test(line)) {
                return line;
            }
        }
        throw new AssertionError("the Python peer did not answer within " + timeout + "; it said " + pythonLines);
    }

    private static boolean pythonAvailable() {
        if (!Files.isExecutable(Path.of(PYTHON)) || !Files.exists(Path.of("python", "rail_peer.py"))) {
            return false;
        }
        try {
            Process check = new ProcessBuilder(PYTHON, "-c",
                    "import sys; sys.path.insert(0, '../../../agentspaces-python'); import agentspaces.peer")
                    .redirectErrorStream(true).start();
            return check.waitFor(30, TimeUnit.SECONDS) && check.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
