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
                    List.of("chat"), Duration.ofMinutes(5), Map.of("upstream", "test"), scheduler.scheduler())) {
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
}
