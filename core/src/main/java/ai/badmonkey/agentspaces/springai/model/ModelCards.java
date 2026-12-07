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
package ai.badmonkey.agentspaces.springai.model;

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.ad.ModelCard;
import ai.badmonkey.agentspaces.api.spi.Authorizer;
import ai.badmonkey.agentspaces.identity.AdvertisementSigner;
import ai.badmonkey.agentspaces.springai.FleetContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ScheduledFuture;

/**
 * Signed {@link ModelCard} publishing and authorized discovery for the fleet model service (SPEC §6.1a.1).
 *
 * <p>A model server publishes a signed {@link ModelCard} per served model and refreshes it on a
 * {@link TaskScheduler} before its lease expires. Callers resolve a card for a task (for example {@code chat})
 * only from issuers and servers permitted {@link Authorizer.Operation#MODEL_SERVE} for that model, preventing
 * unauthorized peers from hijacking model routing.
 */
public final class ModelCards {

    /** Default card lease; refreshed at a third of this duration. */
    public static final Duration DEFAULT_TTL = Duration.ofMinutes(15);

    private static final System.Logger LOG = System.getLogger(ModelCards.class.getName());

    private ModelCards() {
    }

    /**
     * Signs and publishes a {@link ModelCard} naming this peer as a server of {@code model}.
     *
     * @param fleet      the fleet context
     * @param model      the model name
     * @param tasks      served task kinds (for example {@code List.of("chat")})
     * @param ttl        the card's lease duration
     * @param provenance optional provenance metadata
     * @return the published card
     */
    public static ModelCard publish(FleetContext fleet, String model, List<String> tasks, Duration ttl,
                                    Map<String, String> provenance) {
        Objects.requireNonNull(fleet, "fleet");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(tasks, "tasks");
        Objects.requireNonNull(ttl, "ttl");
        AgentSpaces.GroupContext group = fleet.group();
        Instant issued = group.clock() != null ? group.clock().instant() : Instant.now();
        ModelCard card = new ModelCard(
                "aspace://" + group.id().value() + "/model/" + model + "@1/" + fleet.peerId().value(),
                fleet.peerId(), group.id(), issued, ttl, model, "1", tasks, "text", Map.of(),
                "Apache-2.0", provenance == null ? Map.of() : provenance, Map.of(), Map.of(),
                Map.of(), "provider", List.of(fleet.peerId()));
        if (group.discovery() != null) {
            group.discovery().publish(new AdvertisementSigner().sign(card, fleet.identity()));
        }
        return card;
    }

    /**
     * Finds the first authorized {@link ModelCard} (ordered by model name) that serves {@code task} and names at
     * least one authorized server peer.
     *
     * @param fleet the fleet context (supplies discovery and authorizer)
     * @param task  the task kind, such as {@code chat}
     * @return the matching authorized card, if any
     */
    public static Optional<ModelCard> find(FleetContext fleet, String task) {
        Objects.requireNonNull(fleet, "fleet");
        Objects.requireNonNull(task, "task");
        AgentSpaces.GroupContext group = fleet.group();
        if (group.discovery() == null) {
            return Optional.empty();
        }
        return group.discovery().find(ModelCard.class, card -> isAuthorized(fleet, card, task)).stream()
                .min(Comparator.comparing(ModelCard::name));
    }

    /**
     * Waits up to {@code within} for an authorized {@link ModelCard} serving {@code task}.
     *
     * @param fleet  the fleet context
     * @param task   the task kind, such as {@code chat}
     * @param within how long to wait
     * @return the authorized card
     * @throws IllegalStateException if no authorized card arrives within {@code within}, or if interrupted
     */
    public static ModelCard resolve(FleetContext fleet, String task, Duration within) {
        Objects.requireNonNull(within, "within");
        long deadline = System.nanoTime() + within.toNanos();
        while (true) {
            Optional<ModelCard> card = find(fleet, task);
            if (card.isPresent()) {
                return card.get();
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("no authorized model card serves '" + task + "' in group '"
                        + fleet.groupName() + "' within " + within);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted looking for a model card serving '" + task + "'", e);
            }
        }
    }

    /** Whether both the card's issuer and at least one listed server are permitted {@code MODEL_SERVE} for the model. */
    static boolean isAuthorized(FleetContext fleet, ModelCard card, String task) {
        if (!card.serves(task) || card.servers().isEmpty()) {
            return false;
        }
        Authorizer authorizer = fleet.authorizer();
        if (!authorizer.permits(card.issuer(), Authorizer.Operation.MODEL_SERVE, card.name())) {
            return false;
        }
        return card.servers().stream()
                .anyMatch(server -> authorizer.permits(server, Authorizer.Operation.MODEL_SERVE, card.name()));
    }

    /**
     * Publishes signed {@link ModelCard}s for a peer's served models on lifecycle start and refreshes them on a
     * {@link TaskScheduler} before their lease expires.
     */
    public static final class Publisher implements SmartLifecycle, AutoCloseable {

        private final FleetContext fleet;
        private final List<String> models;
        private final List<String> tasks;
        private final Duration ttl;
        private final Map<String, String> provenance;
        private final TaskScheduler scheduler;
        private volatile ScheduledFuture<?> refresher;
        private volatile List<ModelCard> cards = List.of();
        private volatile boolean running;

        /**
         * Creates a publisher for the given model names.
         *
         * @param fleet      the fleet context
         * @param models     the served model names
         * @param tasks      the tasks each model serves (for example {@code List.of("chat")})
         * @param ttl        the card lease
         * @param provenance optional provenance metadata
         * @param scheduler  the scheduler for periodic re-publication
         */
        public Publisher(FleetContext fleet, List<String> models, List<String> tasks, Duration ttl,
                         Map<String, String> provenance, TaskScheduler scheduler) {
            this.fleet = Objects.requireNonNull(fleet, "fleet");
            this.models = List.copyOf(Objects.requireNonNull(models, "models"));
            this.tasks = List.copyOf(Objects.requireNonNull(tasks, "tasks"));
            this.ttl = Objects.requireNonNull(ttl, "ttl");
            this.provenance = provenance == null ? Map.of() : Map.copyOf(provenance);
            this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        }

        /** The most recently published cards. */
        public List<ModelCard> cards() {
            return cards;
        }

        @Override
        public synchronized void start() {
            if (running) {
                return;
            }
            publishAllSafely();
            Duration period = ttl.dividedBy(3);
            if (period.compareTo(Duration.ofSeconds(1)) < 0) {
                period = Duration.ofSeconds(1);
            }
            refresher = scheduler.scheduleWithFixedDelay(this::publishAllSafely,
                    Instant.now().plus(period), period);
            running = true;
        }

        @Override
        public synchronized void stop() {
            running = false;
            ScheduledFuture<?> task = refresher;
            refresher = null;
            if (task != null) {
                task.cancel(false);
            }
        }

        @Override
        public void close() {
            stop();
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        /** Runs alongside {@link ModelServer}, after {@code AgentSpacesLifecycle}. */
        @Override
        public int getPhase() {
            return ModelServer.PHASE;
        }

        void publishAllSafely() {
            List<ModelCard> published = new ArrayList<>(models.size());
            for (String model : models) {
                try {
                    published.add(publish(fleet, model, tasks, ttl, provenance));
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING,
                            "model-card publish failed for '" + model + "'; will retry on next refresh", e);
                }
            }
            if (!published.isEmpty()) {
                this.cards = List.copyOf(published);
            }
        }
    }
}
