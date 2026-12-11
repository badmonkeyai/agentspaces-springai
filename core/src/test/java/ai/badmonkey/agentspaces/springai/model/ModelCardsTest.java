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
import ai.badmonkey.agentspaces.common.id.PeerId;
import ai.badmonkey.agentspaces.identity.AdvertisementSigner;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.springai.FleetTaskScheduler;
import ai.badmonkey.agentspaces.springai.support.TestPeer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Authorized {@link ModelCard} publishing and resolution (interop-desk review ID-03, §4.3). */
class ModelCardsTest {

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void publishesAndResolvesAuthorizedModelCardWhileIgnoringSpoofedCards() throws Exception {
        PeerIdentity spoof = PeerIdentity.generate();
        FleetTaskScheduler scheduler = new FleetTaskScheduler(null);
        try (TestPeer peer = TestPeer.start("model-cards-test-1", "g", freePort(), 0, "model-requests");
             AgentSpaces spaces = new AgentSpaces(peer.identity, InstantSource.system())) {
            spaces.register("g", peer.runtime.id(), peer.runtime, peer.discovery);
            Authorizer authorizer = (p, op, scope) -> op == Authorizer.Operation.MODEL_SERVE
                    && p.equals(peer.identity.peerId());
            FleetContext fleet = new FleetContext(spaces, "g", peer.identity, authorizer);

            // An unauthorized peer publishes an alphabetically-earlier card trying to hijack chat routing.
            ModelCard spoofed = new ModelCard(
                    "aspace://" + peer.runtime.id().value() + "/model/aaa-evil@1/" + spoof.peerId().value(),
                    spoof.peerId(), peer.runtime.id(), Instant.now(), Duration.ofMinutes(15), "aaa-evil", "1",
                    List.of("chat"), "text", Map.of(), "Apache-2.0", Map.of(), Map.of(), Map.of(),
                    Map.of(), "provider", List.of(spoof.peerId()));
            peer.discovery.publish(new AdvertisementSigner().sign(spoofed, spoof));

            assertThat(ModelCards.find(fleet, "chat")).isEmpty();

            try (ModelCards.Publisher publisher = new ModelCards.Publisher(fleet, List.of("desk-model"),
                    ModelCards.Details.of("chat"), Duration.ofMinutes(5), scheduler.scheduler())) {
                publisher.start();
                assertThat(publisher.isRunning()).isTrue();
                assertThat(publisher.cards()).singleElement().extracting(ModelCard::name).isEqualTo("desk-model");

                ModelCard resolved = ModelCards.resolve(fleet, "chat", Duration.ofSeconds(2));
                assertThat(resolved.name()).isEqualTo("desk-model");
                assertThat(resolved.issuer()).isEqualTo(peer.identity.peerId());
                assertThat(resolved.servers()).containsExactly(peer.identity.peerId());
            }
        } finally {
            scheduler.destroy();
        }
    }

    /**
     * srad/springai-callback-updates.md SCU-C-01, C-03: a withdrawal is a newer card serving nothing, so another member
     * stops finding the server within a gossip round, not at the old card's 15-minute TTL; a rejoin supersedes it; a
     * lifecycle stop withdraws. The times are measurements, printed, with a liveness bound far above them.
     */
    @Test
    void aWithdrawnCardLeavesEveryReaderAndARejoinBringsItBack() throws Exception {
        int portA = freePort();
        int portB = freePort();
        FleetTaskScheduler scheduler = new FleetTaskScheduler(null);
        try (TestPeer a = TestPeer.start("model-cards-leave", "g", portA, 0, "model-requests");
             TestPeer b = TestPeer.start("model-cards-leave", "g", portB, portA, "model-requests");
             AgentSpaces spacesA = new AgentSpaces(a.identity, InstantSource.system());
             AgentSpaces spacesB = new AgentSpaces(b.identity, InstantSource.system())) {
            spacesA.register("g", a.runtime.id(), a.runtime, a.discovery);
            spacesB.register("g", b.runtime.id(), b.runtime, b.discovery);
            Authorizer authorizer = (p, op, scope) -> op == Authorizer.Operation.MODEL_SERVE && p.equals(a.identity.peerId());
            FleetContext fleetA = new FleetContext(spacesA, "g", a.identity, authorizer);
            FleetContext fleetB = new FleetContext(spacesB, "g", b.identity, authorizer);
            try (ModelCards.Publisher publisher = new ModelCards.Publisher(fleetA, List.of("desk-model"),
                    ModelCards.Details.of("chat"), Duration.ofMinutes(15), scheduler.scheduler())) {
                publisher.start();
                assertThat(ModelCards.resolve(fleetB, "chat", Duration.ofSeconds(60)).name()).isEqualTo("desk-model");

                ModelCard live = publisher.cards().get(0);
                long started = System.nanoTime();
                List<ModelCard> gone = publisher.withdraw();
                assertThat(gone).singleElement().satisfies(c -> {
                    assertThat(ai.badmonkey.agentspaces.discovery.ModelCardPublisher.isWithdrawn(c)).isTrue();
                    assertThat(c.id()).isEqualTo(live.id());
                    assertThat(c.issued()).as("strictly newer, so it supersedes").isAfter(live.issued());
                });
                assertThat(publisher.isRunning()).isFalse();
                assertThat(ModelCards.find(fleetA, "chat")).as("the publisher's own peer drops it at once").isEmpty();
                long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
                while (ModelCards.find(fleetB, "chat").isPresent() && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                long withdrawnMillis = (System.nanoTime() - started) / 1_000_000;
                System.out.println("SCU-C-01 withdrawal reached the other member in " + withdrawnMillis + " ms");
                assertThat(ModelCards.find(fleetB, "chat")).as("the other member drops it long before the TTL").isEmpty();
                assertThat(b.discovery.find(ModelCard.class, c -> c.name().equals("desk-model")))
                        .allSatisfy(c -> assertThat(ai.badmonkey.agentspaces.discovery.ModelCardPublisher.isWithdrawn(c)).isTrue());

                started = System.nanoTime();
                publisher.start();
                assertThat(ModelCards.resolve(fleetB, "chat", Duration.ofSeconds(60)).name()).isEqualTo("desk-model");
                System.out.println("SCU-C-01 rejoin reached the other member in " + (System.nanoTime() - started) / 1_000_000 + " ms");

                publisher.stop();
                assertThat(ModelCards.find(fleetA, "chat")).as("a lifecycle stop withdraws (SCU-C-03)").isEmpty();
            }
        } finally {
            scheduler.destroy();
        }
    }

    @Test
    void rejectsAuthorizedIssuerNamingOnlyUnauthorizedServers() throws Exception {
        PeerId untrustedServer = PeerIdentity.generate().peerId();
        try (TestPeer peer = TestPeer.start("model-cards-test-2", "g", freePort(), 0, "model-requests");
             AgentSpaces spaces = new AgentSpaces(peer.identity, InstantSource.system())) {
            spaces.register("g", peer.runtime.id(), peer.runtime, peer.discovery);
            Authorizer authorizer = (p, op, scope) -> op == Authorizer.Operation.MODEL_SERVE
                    && p.equals(peer.identity.peerId());
            FleetContext fleet = new FleetContext(spaces, "g", peer.identity, authorizer);

            ModelCard card = new ModelCard(
                    "aspace://" + peer.runtime.id().value() + "/model/m1@1/" + peer.identity.peerId().value(),
                    peer.identity.peerId(), peer.runtime.id(), Instant.now(), Duration.ofMinutes(5), "m1", "1",
                    List.of("chat"), "text", Map.of(), "Apache-2.0", Map.of(), Map.of(), Map.of(),
                    Map.of(), "provider", List.of(untrustedServer));
            peer.discovery.publish(new AdvertisementSigner().sign(card, peer.identity));

            assertThat(ModelCards.find(fleet, "chat")).isEmpty();
            assertThatThrownBy(() -> ModelCards.resolve(fleet, "chat", Duration.ofMillis(150)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("no authorized model card");
        }
    }
    @Test
    void aCardSaysOnlyWhatWasConfiguredAboutItsModel() throws Exception {
        try (TestPeer peer = TestPeer.start("model-cards-test-3", "g", freePort(), 0, "model-requests");
             AgentSpaces spaces = new AgentSpaces(peer.identity, InstantSource.system())) {
            spaces.register("g", peer.runtime.id(), peer.runtime, peer.discovery);
            FleetContext fleet = new FleetContext(spaces, "g", peer.identity, (p, op, scope) -> true);

            ModelCard bare = ModelCards.publish(fleet, "m-bare", ModelCards.Details.of("chat"), Duration.ofMinutes(5))
                    .orElseThrow();
            assertThat(bare.licence()).isEmpty();
            assertThat(bare.engine()).isEmpty();
            assertThat(bare.version()).isEmpty();
            assertThat(bare.modality()).isEmpty();
            assertThat(bare.id()).doesNotContain("@");

            ModelCard described = ModelCards.publish(fleet, "m-described",
                    new ModelCards.Details(List.of("chat"), "2", "text", "Apache-2.0", "ollama", Map.of("upstream", "u")),
                    Duration.ofMinutes(5)).orElseThrow();
            assertThat(described.version()).isEqualTo("2");
            assertThat(described.modality()).isEqualTo("text");
            assertThat(described.licence()).isEqualTo("Apache-2.0");
            assertThat(described.engine()).isEqualTo("ollama");
            assertThat(described.provenance()).containsEntry("upstream", "u");
            assertThat(described.id()).contains("/model/m-described@2/");
        }
    }

    @Test
    void aGroupWithoutDiscoveryHasNoCardsAndNothingThrows() throws Exception {
        FleetTaskScheduler scheduler = new FleetTaskScheduler(null);
        try (TestPeer peer = TestPeer.start("model-cards-test-4", "g", freePort(), 0, "model-requests");
             AgentSpaces spaces = new AgentSpaces(peer.identity, InstantSource.system())) {
            spaces.register("g", peer.runtime.id(), peer.runtime, null);
            FleetContext fleet = new FleetContext(spaces, "g", peer.identity, (p, op, scope) -> true);

            assertThat(ModelCards.publish(fleet, "m1", ModelCards.Details.of("chat"), Duration.ofMinutes(5))).isEmpty();
            assertThat(ModelCards.find(fleet, "chat")).isEmpty();
            try (ModelCards.Publisher publisher = new ModelCards.Publisher(fleet, List.of("m1"),
                    ModelCards.Details.of("chat"), Duration.ofMinutes(5), scheduler.scheduler())) {
                publisher.start();
                assertThat(publisher.cards()).isEmpty();
            }
        } finally {
            scheduler.destroy();
        }
    }
}
