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

import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.agent.ResumeState;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.graph.NodeResumeState;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link SpaceCheckpointStore} beyond the shared contract: SAA-K-01, K-03, K-07, Q-SEC-05, and the §3.9 records. */
class SpaceCheckpointStoreTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final PeerIdentity identity = PeerIdentity.generate();
    private final LocalSpace space = LocalSpace.builder("checkpoints", identity.agent("host")).build();

    @AfterEach
    void close() {
        space.close();
    }

    private SpaceCheckpointStore store(boolean trustAll, long maxBytes) {
        return new SpaceCheckpointStore(space, "desk", "fp-1", "1.2.0", "0.8.0",
                path -> path.endsWith("/triage") ? "com.example.Disruption" : "", writer -> trustAll,
                Duration.ofHours(1), maxBytes);
    }

    private static ResumeState after(String node, int turns) {
        ResumeState leaf = NodeResumeState.forLeaf(node, NODES.objectNode().put("trip", "T1"), List.of(), Map.of(), null,
                NODES.stringNode("in"));
        ResumeState served = ResumeState.forNonLeaf("desk", List.of(), Map.of(), leaf, null, NODES.stringNode("in"));
        return ResumeState.forNonLeaf("run", java.util.stream.IntStream.range(0, turns)
                .<tools.jackson.databind.JsonNode>mapToObj(i -> NODES.objectNode().put("text", "turn " + i)).toList(),
                Map.of(), served, null, NODES.stringNode("in"));
    }

    @Test
    void aCheckpointRecordsWhereTheRunStandsAndWhoWroteIt() {
        SpaceCheckpointStore store = store(true, 1 << 20);
        RunIdentification run = new RunIdentification("s", "desk:e-1");
        store.beginRun(run.runId(), 2);
        store.save(run, after("triage", 1));
        AgentCheckpoint checkpoint = store.latest(run.runId()).orElseThrow();
        assertThat(checkpoint.agent()).isEqualTo("desk");
        assertThat(checkpoint.seq()).isEqualTo(1);
        assertThat(checkpoint.attempt()).isEqualTo(2);
        assertThat(checkpoint.fingerprint()).isEqualTo("fp-1");
        assertThat(checkpoint.agentVersion()).isEqualTo("1.2.0");
        assertThat(checkpoint.resumePath()).isEqualTo("run/desk/triage");
        assertThat(checkpoint.resumeSchema()).isEqualTo("com.example.Disruption");
        assertThat(checkpoint.format()).isEqualTo("saa/0.8.0;jackson3-json");
        assertThat(checkpoint.state()).isEqualTo(AgentCheckpoint.ACTIVE);
    }

    @Test
    void aLaterSaveSupersedesAllButThePreviousSoTwoCheckpointsAreLeft() throws Exception {
        SpaceCheckpointStore store = store(true, 1 << 20);
        RunIdentification run = new RunIdentification("s", "desk:e-2");
        store.save(run, after("triage", 1));
        store.save(run, after("options", 2));
        store.save(run, after("approve", 3));
        assertThat(store.latest(run.runId()).orElseThrow().seq()).isEqualTo(3);
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (space.readAll(Template.of(AgentCheckpoint.class), 10).size() > 2 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        // the newest and the one before it, for a replica the newest has not reached (SAA-Q-REL-02)
        assertThat(space.readAll(Template.of(AgentCheckpoint.class), 10)).extracting(AgentCheckpoint::resumePath)
                .hasSize(2).anyMatch(p -> p.endsWith("/approve")).anyMatch(p -> p.endsWith("/options"));
        assertThat(store.writes).hasValue(3);
    }

    @Test
    void aCheckpointFromAWriterThatDoesNotServeTheAgentIsIgnoredAndCounted() {
        RunIdentification run = new RunIdentification("s", "desk:e-3");
        store(true, 1 << 20).save(run, after("triage", 1));
        SpaceCheckpointStore distrustful = store(false, 1 << 20);
        assertThat(distrustful.latest(run.runId())).isEmpty();
        assertThat(distrustful.getLatestSnapshot(run)).isNull();
        assertThat(distrustful.untrusted.get()).isPositive();
    }

    @Test
    void aCheckpointOverTheCapFailsTheSaveNamingTheKey() {
        assertThatThrownBy(() -> store(true, 64).save(new RunIdentification("s", "desk:e-4"), after("triage", 5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("agentspaces.springai.agent.checkpoint.max-bytes");
    }

    @Test
    void lapsesAreCountedPerRunAndGoWithTheRun() {
        SpaceCheckpointStore store = store(true, 1 << 20);
        RunIdentification run = new RunIdentification("s", "desk:e-5");
        store.save(run, after("triage", 1));
        store.lapse(new AgentLapse(run.runId(), "desk", "peer-a", "2.0.0", "2.0.0", "1.2.0", "too old", 1L));
        store.lapse(new AgentLapse(run.runId(), "desk", "peer-b", "2.0.0", "2.0.0", "1.2.0", "too old", 2L));
        store.lapse(new AgentLapse("desk:other", "desk", "peer-a", "2.0.0", "2.0.0", "1.2.0", "too old", 3L));
        assertThat(store.lapses(run.runId())).isEqualTo(2);
        store.delete(run);
        assertThat(store.lapses(run.runId())).isZero();
        assertThat(store.latest(run.runId())).isEmpty();
        assertThat(store.lapses("desk:other")).isEqualTo(1);
    }
}
