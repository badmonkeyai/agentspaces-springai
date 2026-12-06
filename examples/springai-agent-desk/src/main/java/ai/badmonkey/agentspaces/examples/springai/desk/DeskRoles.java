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

import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.Rebooking;
import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet.TravelerMessage;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * One role of the desk per process, for the Docker Compose file: {@code approvals}, {@code rail}, {@code replica} or
 * {@code caller}. Each binds {@code 0.0.0.0:$PORT}, joins through {@code $SEED} and advertises {@code $ADVERTISE}
 * (its service name), so peers in other containers can dial it. The approvals desk writes its card id to
 * {@code $DESK_CARD_FILE}, where the replicas read it. The caller sends three travellers' messages, prints each
 * rebooking and exits, so {@code docker compose up --exit-code-from caller} is a pass or a fail.
 */
public final class DeskRoles {

    private DeskRoles() {
    }

    public static void main(String[] args) throws Exception {
        String role = args.length > 0 ? args[0] : env("ROLE", "");
        int port = Integer.parseInt(env("PORT", "7951"));
        Map<String, Object> properties = properties(port, env("SEED", ""), env("ADVERTISE", ""));
        Path deskCard = Path.of(env("DESK_CARD_FILE", "/shared/desk-card"));
        switch (role) {
            case "approvals" -> {
                ConfigurableApplicationContext app = DeskFleet.start(DeskFleet.ApprovalsApp.class, properties);
                ApprovalsDesk desk = app.getBean(ApprovalsDesk.class);
                Files.createDirectories(deskCard.getParent());
                Files.writeString(deskCard, desk.cardId(), StandardCharsets.UTF_8);
                System.out.println("approvals desk " + desk.cardId());
                while (true) {
                    desk.approveNext(Duration.ofSeconds(30), "duty manager");
                }
            }
            case "rail" -> {
                DeskFleet.start(DeskFleet.RailApp.class, properties);
                Thread.currentThread().join();
            }
            case "replica" -> {
                String card = awaitFile(deskCard, Duration.ofMinutes(2));
                properties.putAll(replicaOnly(card, Duration.parse(env("LEASE", "PT20S"))));
                DeskFleet.start(DeskFleet.ReplicaApp.class, properties);
                Thread.currentThread().join();
            }
            case "caller" -> {
                ConfigurableApplicationContext app = DeskFleet.start(DeskFleet.CallerApp.class, properties);
                FleetAgents agents = app.getBean(FleetAgents.class);
                DeskCalls.awaitCard(agents, Duration.ofMinutes(2));
                var desk = agents.agent(DeskFleet.SERVING, TravelerMessage.class, Rebooking.class);
                for (TravelerMessage message : List.of(
                        new TravelerMessage("ana", "My flight LH400 to Frankfurt was cancelled by a storm"),
                        new TravelerMessage("ben", "Flight BA117 to London cancelled by a strike"),
                        new TravelerMessage("cho", "AF22 to Paris is cancelled, fog"))) {
                    System.out.println("rebooking: " + desk.result(message).output());
                }
                app.close();
                System.exit(0);
            }
            default -> throw new IllegalArgumentException("role must be approvals, rail, replica or caller, not '"
                    + role + "'");
        }
    }

    /** A node's properties, listening on every interface and advertising the address other containers dial. */
    static Map<String, Object> properties(int port, String seed, String advertise) {
        Map<String, Object> properties = DeskFleet.node(port, 0);
        properties.put("agentspaces.bind", "0.0.0.0:" + port);
        if (!seed.isBlank()) {
            properties.put("agentspaces.groups[0].seeds[0]", seed);
        }
        if (!advertise.isBlank()) {
            properties.put("agentspaces.advertise", advertise);
        }
        return properties;
    }

    /** The serving's properties of {@link DeskFleet#replica}, without the node's. */
    private static Map<String, Object> replicaOnly(String deskCard, Duration lease) {
        Map<String, Object> all = DeskFleet.replica(0, 0, deskCard, lease);
        all.keySet().removeIf(key -> !key.startsWith("agentspaces.springai."));
        return all;
    }

    private static String awaitFile(Path file, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!Files.exists(file) || Files.readString(file).isBlank()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("no desk card id in " + file + " within " + timeout);
            }
            Thread.sleep(500);
        }
        return Files.readString(file, StandardCharsets.UTF_8).trim();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
