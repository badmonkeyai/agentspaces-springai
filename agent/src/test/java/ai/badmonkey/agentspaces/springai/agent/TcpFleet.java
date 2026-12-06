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
package ai.badmonkey.agentspaces.springai.agent;

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.ad.GroupAdvertisement;
import ai.badmonkey.agentspaces.api.ad.PeerAdvertisement;
import ai.badmonkey.agentspaces.api.space.ConflictStrategyType;
import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.discovery.AdCache;
import ai.badmonkey.agentspaces.discovery.DiscoveryService;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.peering.membership.GroupMembership;
import ai.badmonkey.agentspaces.peering.node.GroupRuntime;
import ai.badmonkey.agentspaces.peering.node.PeerNode;
import ai.badmonkey.agentspaces.peering.transport.TcpTransport;
import ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Real peers of one group over loopback TCP, each with discovery, a facade, and replicated {@code desk} and
 * {@code checkpoints} spaces: the stand-in for replicas and callers on separate machines.
 */
final class TcpFleet implements AutoCloseable {

    /** One peer. */
    record Peer(PeerIdentity identity, PeerNode node, int port, AgentSpaces spaces, AgentSpaces.GroupContext group,
                ReplicatedSpace desk, ReplicatedSpace checkpoints, AutoCloseable content) implements AutoCloseable {
        @Override
        public void close() {
            spaces.close();
            desk.close();
            checkpoints.close();
            try {
                content.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            node.close();
        }
    }

    private final String founding = "saa-tcp-fleet-" + UUID.randomUUID();
    private final List<AutoCloseable> closing = new ArrayList<>();

    /** Closes with the fleet, before the peers that came before it. */
    <T extends AutoCloseable> T closeLater(T closeable) {
        closing.add(closeable);
        return closeable;
    }

    Peer peer(int seedPort) throws Exception {
        return peer(seedPort, 0);
    }

    /**
     * A peer whose checkpoint space escalates bodies over {@code bulkAbove} bytes to the content swarm (AS-077), as a
     * deployment with bulk payloads does; 0 keeps every body inline.
     */
    Peer peer(int seedPort, long bulkAbove) throws Exception {
        PeerIdentity identity = PeerIdentity.generate();
        PeerNode node = PeerNode.builder(identity).build();
        int port = ai.badmonkey.agentspaces.test.Ports.free();
        node.listen(new TcpTransport(), "127.0.0.1:" + port);
        GroupId groupId = GroupId.fromFounding(founding.getBytes(StandardCharsets.UTF_8));
        GroupAdvertisement group = new GroupAdvertisement("aspace://" + groupId.value(),
                PeerIdentity.generate().peerId(), groupId, Instant.EPOCH, Duration.ofDays(365), "desk-group",
                GroupAdvertisement.MembershipPolicy.OPEN, ConflictStrategyType.LEASE_RACE,
                GroupAdvertisement.GossipParameters.defaults());
        List<PeerAdvertisement.Endpoint> seeds = seedPort == 0 ? List.of()
                : List.of(new PeerAdvertisement.Endpoint("tcp", "127.0.0.1:" + seedPort, 0));
        GroupRuntime runtime = node.joinGroup(group,
                new GroupMembership.Config(Duration.ofSeconds(30), Duration.ofSeconds(2), 2), seeds);
        CborCodec codec = CborCodec.defaultCodec();
        DiscoveryService discovery = new DiscoveryService(runtime, new AdCache(codec, InstantSource.system()), codec,
                identity.peerId());
        ReplicatedSpace desk = ReplicatedSpace.builder(runtime, "desk", identity, "host")
                .settleWindow(Duration.ofMillis(100)).build();
        ReplicatedSpace.Builder checkpointSpace = ReplicatedSpace.builder(runtime, "checkpoints", identity, "host")
                .settleWindow(Duration.ofMillis(100));
        AutoCloseable content = () -> { };
        if (bulkAbove > 0) {
            ai.badmonkey.agentspaces.peering.blocks.BlockExchange blocks =
                    new ai.badmonkey.agentspaces.peering.blocks.BlockExchange(runtime, codec);
            ReplicatedSpace contentSpace = ReplicatedSpace.builder(runtime, "content", identity, "content")
                    .settleWindow(Duration.ZERO).blocks(blocks).build();
            ai.badmonkey.agentspaces.content.Content swarm = ai.badmonkey.agentspaces.content.Content.builder(
                            new ai.badmonkey.agentspaces.capabilities.runtime.CapabilityPipes(runtime, codec), runtime,
                            contentSpace, identity.peerId())
                    .codec(codec).store(new ai.badmonkey.agentspaces.content.MemoryPieceStore()).blocks(blocks).build();
            runtime.onTick(swarm::tick);
            swarm.start();
            checkpointSpace.blocks(blocks).bulk(new ai.badmonkey.agentspaces.content.SpacePayloads(swarm), bulkAbove);
            content = () -> {
                swarm.close();
                contentSpace.close();
            };
        }
        ReplicatedSpace checkpoints = checkpointSpace.build();
        AgentSpaces spaces = new AgentSpaces(identity, InstantSource.system());
        AgentSpaces.GroupContext context = spaces.register("desk-group", groupId, runtime, discovery)
                .space("desk", desk).space("checkpoints", checkpoints);
        node.startTicking(Duration.ofMillis(200));
        return closeLater(new Peer(identity, node, port, spaces, context, desk, checkpoints, content));
    }

    @Override
    public void close() throws Exception {
        for (AutoCloseable c : closing.reversed()) {
            c.close();
        }
    }
}
