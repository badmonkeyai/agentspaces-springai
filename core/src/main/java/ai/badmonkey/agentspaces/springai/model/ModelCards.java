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
import ai.badmonkey.agentspaces.discovery.DiscoveryService;
import ai.badmonkey.agentspaces.discovery.ModelCardPublisher;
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
 * <p>A model server publishes a signed {@link ModelCard} per served model and publishes it again on a
 * {@link TaskScheduler} before its lease runs out. Callers resolve a card for a task (for example {@code chat}) only
 * from issuers and servers permitted {@link Authorizer.Operation#MODEL_SERVE} for that model, so an unauthorized peer
 * cannot redirect model requests. In a group wired without discovery there are no cards: publishing does nothing (and
 * says so once) and finding finds nothing.
 */
public final class ModelCards {

    /** Default card lease; published again at a third of this duration. */
    public static final Duration DEFAULT_TTL = Duration.ofMinutes(15);

    private static final System.Logger LOG = System.getLogger(ModelCards.class.getName());

    private ModelCards() {
    }

    /**
     * What a card says about its model, beyond its name and server. A value nobody configured stays empty rather than
     * claiming something about the model.
     *
     * @param tasks      the task kinds served, e.g. {@code chat}
     * @param version    the model's version; empty when unknown
     * @param modality   the modality, e.g. {@code text}; empty when unknown
     * @param licence    the licence identifier; empty when unknown
     * @param engine     what serves it: {@code provider}, {@code ollama}, ...; empty when unknown
     * @param provenance provenance metadata, e.g. {@code upstream}
     */
    public record Details(List<String> tasks, String version, String modality, String licence, String engine,
                          Map<String, String> provenance) {

        public Details {
            tasks = List.copyOf(Objects.requireNonNull(tasks, "tasks"));
            version = version == null ? "" : version;
            modality = modality == null ? "" : modality;
            licence = licence == null ? "" : licence;
            engine = engine == null ? "" : engine;
            provenance = provenance == null ? Map.of() : Map.copyOf(provenance);
        }

        /** A card that says only which tasks the model serves. */
        public static Details of(String... tasks) {
            return new Details(List.of(tasks), "", "", "", "", Map.of());
        }

        ModelCardPublisher.Details neutral() {
            return new ModelCardPublisher.Details(tasks, version, modality, licence, engine, provenance);
        }
    }

    /**
     * The group's discovery service, or empty when the group was wired without one.
     *
     * @param group the group
     * @return its discovery service
     */
    static Optional<DiscoveryService> discovery(AgentSpaces.GroupContext group) {
        try {
            return Optional.of(group.discovery());
        } catch (IllegalStateException e) {
            return Optional.empty();
        }
    }

    /**
     * Signs and publishes a {@link ModelCard} naming this peer as a server of {@code model}.
     *
     * @param fleet   the fleet context
     * @param model   the model name
     * @param details what the card says about the model
     * @param ttl     the card's lease
     * @return the card, or empty when the group has no discovery to publish it in
     */
    public static Optional<ModelCard> publish(FleetContext fleet, String model, Details details, Duration ttl) {
        return publish(fleet, model, details, ttl, null);
    }

    /** As {@link #publish(FleetContext, String, Details, Duration)}, issued at {@code issued} (null for now). */
    static Optional<ModelCard> publish(FleetContext fleet, String model, Details details, Duration ttl, Instant issued) {
        Objects.requireNonNull(fleet, "fleet");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(details, "details");
        Objects.requireNonNull(ttl, "ttl");
        AgentSpaces.GroupContext group = fleet.group();
        Optional<DiscoveryService> discovery = discovery(group);
        if (discovery.isEmpty()) {
            return Optional.empty();
        }
        Instant at = issued != null ? issued : group.clock() != null ? group.clock().instant() : Instant.now();
        // one card shape for every framework (srad/springai-callback-updates.md SCU-C-02)
        ModelCard card = ModelCardPublisher.card(group.id(), fleet.peerId(), model, details.neutral(), at, ttl);
        discovery.get().publish(new AdvertisementSigner().sign(card, fleet.identity()));
        return Optional.of(card);
    }

    /**
     * Finds the first authorized {@link ModelCard} (ordered by model name) that serves {@code task} and names at
     * least one authorized server.
     *
     * @param fleet the fleet context (supplies discovery and authorizer)
     * @param task  the task kind, such as {@code chat}
     * @return the matching authorized card, if any
     */
    public static Optional<ModelCard> find(FleetContext fleet, String task) {
        Objects.requireNonNull(fleet, "fleet");
        Objects.requireNonNull(task, "task");
        return discovery(fleet.group()).flatMap(d -> d.find(ModelCard.class, card -> isAuthorized(fleet, card, task))
                .stream().min(Comparator.comparing(ModelCard::name)));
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
        private final Details details;
        private final Duration ttl;
        private final TaskScheduler scheduler;
        private volatile boolean saidNoDiscovery;
        private volatile ScheduledFuture<?> refresher;
        private volatile List<ModelCard> cards = List.of();
        private volatile boolean running;
        /** The last issue time per card id, so a withdrawal and a rejoin order on the wire (SCU-C-01). */
        private final Map<String, Instant> lastIssued = new java.util.concurrent.ConcurrentHashMap<>();

        /**
         * Creates a publisher for the given model names.
         *
         * @param fleet     the fleet context
         * @param models    the served model names
         * @param details   what each card says about its model
         * @param ttl       the card lease
         * @param scheduler the scheduler for publishing again
         */
        public Publisher(FleetContext fleet, List<String> models, Details details, Duration ttl,
                         TaskScheduler scheduler) {
            this.fleet = Objects.requireNonNull(fleet, "fleet");
            this.models = List.copyOf(Objects.requireNonNull(models, "models"));
            this.details = Objects.requireNonNull(details, "details");
            this.ttl = Objects.requireNonNull(ttl, "ttl");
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
            running = true; // before the first publish: a refresh publishes only while running
            publishAllSafely();
            Duration period = ttl.dividedBy(3);
            if (period.compareTo(Duration.ofSeconds(1)) < 0) {
                period = Duration.ofSeconds(1);
            }
            refresher = scheduler.scheduleWithFixedDelay(this::publishAllSafely,
                    Instant.now().plus(period), period);
        }

        /**
         * Stops refreshing and withdraws the cards now (srad/springai-callback-updates.md SCU-C-03): a lifecycle stop is
         * a leave, so readers drop this server within a gossip round instead of at the cards' TTL.
         */
        @Override
        public synchronized void stop() {
            withdraw();
        }

        /**
         * Withdraws the cards now and stops refreshing them (SCU-C-01): each is issued again, later, serving no task and
         * naming no server ({@link ModelCardPublisher#withdrawn}). {@link #start} rejoins.
         *
         * @return the withdrawn versions published
         */
        public synchronized List<ModelCard> withdraw() {
            running = false;
            ScheduledFuture<?> task = refresher;
            refresher = null;
            if (task != null) {
                task.cancel(false);
            }
            List<ModelCard> out = new ArrayList<>();
            Optional<DiscoveryService> discovery;
            try {
                discovery = discovery(fleet.group());
            } catch (RuntimeException e) {
                discovery = Optional.empty();
            }
            if (discovery.isPresent()) {
                for (ModelCard card : cards) {
                    try {
                        ModelCard gone = ModelCardPublisher.withdrawn(card, nextIssue(card.id()));
                        discovery.get().publish(new AdvertisementSigner().sign(gone, fleet.identity()));
                        out.add(gone);
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "model-card withdrawal failed for '" + card.name()
                                + "'; it lapses at its TTL", e);
                    }
                }
            }
            cards = List.of();
            return out;
        }

        private Instant nextIssue(String id) {
            Instant now = fleet.group().clock() != null ? fleet.group().clock().instant() : Instant.now();
            Instant issued = ModelCardPublisher.after(lastIssued.get(id), now);
            lastIssued.put(id, issued);
            return issued;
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

        synchronized void publishAllSafely() {
            if (!running) {
                return; // a refresh already under way when the cards were withdrawn publishes nothing
            }
            if (discovery(fleet.group()).isEmpty()) {
                if (!saidNoDiscovery) {
                    saidNoDiscovery = true;
                    LOG.log(System.Logger.Level.WARNING, "model cards are not published: group '" + fleet.groupName()
                            + "' has no discovery");
                }
                return;
            }
            List<ModelCard> published = new ArrayList<>(models.size());
            for (String model : models) {
                try {
                    String id = ModelCardPublisher.cardId(fleet.group().id(), model, details.version(), fleet.peerId());
                    publish(fleet, model, details, ttl, nextIssue(id)).ifPresent(published::add);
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
