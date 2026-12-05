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
package ai.badmonkey.agentspaces.springai.agent.checkpoint;

import org.junit.jupiter.api.Test;
import org.springframework.ai.agent.graph.NodeResumeState;
import org.springframework.ai.agent.ResumeState;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.checkpoint.CheckpointStore;
import org.springframework.ai.chat.metadata.DefaultUsage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The behaviour every Spring AI Agent {@link CheckpointStore} must have, as {@code CheckpointFeature} relies on it
 * (srad/agentspaces-springai-agent.md SAA-Q-TST-02). Spring AI Agent 0.8.0 ships no contract test of its own, so
 * this one is checked against its two stores first and against {@code SpaceCheckpointStore} from phase 3.
 *
 * <p>Snapshots are compared by their JSON form, the form {@code FileCheckpointStore} writes, because
 * {@link ResumeState} defines no {@code equals}. Lookups use the same {@link RunIdentification} that saved: both
 * shipped stores key by session and run, so a lookup under another session is left unspecified here.
 */
public abstract class AbstractCheckpointStoreContractTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** A fresh, empty store for each test. */
    protected abstract CheckpointStore newStore();

    @Test
    void aRunNeverSavedHasNoSnapshot() {
        assertThat(newStore().getLatestSnapshot(RunIdentification.random())).isNull();
    }

    @Test
    void aSavedSnapshotReadsBackWhole() {
        CheckpointStore store = newStore();
        RunIdentification run = RunIdentification.random();
        ResumeState saved = nested("desk", "options", "flights", 2);
        store.save(run, saved);
        assertThat(json(store.getLatestSnapshot(run))).isEqualTo(json(saved));
    }

    @Test
    void aLeafNodeKeepsItsKindAndOutput() {
        CheckpointStore store = newStore();
        RunIdentification run = RunIdentification.random();
        store.save(run, nested("desk", "options", "flights", 1));
        ResumeState loaded = store.getLatestSnapshot(run);
        assertThat(loaded).isNotNull();
        assertThat(loaded.getName()).isEqualTo("desk");
        assertThat(loaded.hasChild()).isTrue();
        ResumeState leaf = loaded.getChild().getChild();
        assertThat(leaf).isInstanceOf(NodeResumeState.class);
        assertThat(((NodeResumeState) leaf).getSerializedNodeOutput().get("option").asString()).isEqualTo("flights-1");
    }

    @Test
    void aLaterSaveReplacesTheEarlierOne() {
        CheckpointStore store = newStore();
        RunIdentification run = RunIdentification.random();
        store.save(run, nested("desk", "triage", "triage", 1));
        ResumeState later = nested("desk", "options", "partners", 2);
        store.save(run, later);
        assertThat(json(store.getLatestSnapshot(run))).isEqualTo(json(later));
    }

    @Test
    void usageSurvivesTheRoundTrip() {
        CheckpointStore store = newStore();
        RunIdentification run = RunIdentification.random();
        store.save(run, ResumeState.forLeaf("turn-3", conversation(2), storage(), new DefaultUsage(120, 30),
                NODES.stringNode("hello")));
        ResumeState loaded = store.getLatestSnapshot(run);
        assertThat(loaded.getUsage()).isNotNull();
        assertThat(loaded.getUsage().getPromptTokens()).isEqualTo(120);
        assertThat(loaded.getUsage().getCompletionTokens()).isEqualTo(30);
    }

    @Test
    void deleteRemovesTheSnapshot() {
        CheckpointStore store = newStore();
        RunIdentification run = RunIdentification.random();
        store.save(run, nested("desk", "options", "rail", 1));
        store.delete(run);
        assertThat(store.getLatestSnapshot(run)).isNull();
    }

    @Test
    void deletingARunNeverSavedIsHarmless() {
        CheckpointStore store = newStore();
        store.delete(RunIdentification.random());
        RunIdentification run = RunIdentification.random();
        store.save(run, nested("desk", "options", "rail", 1));
        assertThat(store.getLatestSnapshot(run)).isNotNull();
    }

    @Test
    void runsAreIndependent() {
        CheckpointStore store = newStore();
        RunIdentification first = RunIdentification.random();
        RunIdentification second = RunIdentification.random();
        ResumeState kept = nested("desk", "options", "flights", 1);
        store.save(first, nested("desk", "triage", "triage", 1));
        store.save(second, kept);
        store.delete(first);
        assertThat(store.getLatestSnapshot(first)).isNull();
        assertThat(json(store.getLatestSnapshot(second))).isEqualTo(json(kept));
    }

    /** A graph agent's state: run, then a node, then a completed leaf node with its output. */
    private static ResumeState nested(String agent, String node, String leaf, int round) {
        JsonNode output = NODES.objectNode().put("option", leaf + "-" + round);
        ResumeState leafState = NodeResumeState.forLeaf(leaf, output, conversation(round), storage(), null,
                NODES.stringNode("disruption"));
        ResumeState nodeState = ResumeState.forNonLeaf(node, conversation(round), storage(), leafState, null,
                NODES.stringNode("disruption"));
        return ResumeState.forNonLeaf(agent, conversation(round), storage(), nodeState, null,
                NODES.stringNode("traveller message"));
    }

    private static List<JsonNode> conversation(int turns) {
        return java.util.stream.IntStream.range(0, turns)
                .<JsonNode>mapToObj(i -> NODES.objectNode().put("messageType", i % 2 == 0 ? "USER" : "ASSISTANT")
                        .put("text", "turn " + i))
                .toList();
    }

    private static Map<String, JsonNode> storage() {
        return Map.of("iterations", NODES.numberNode(3));
    }

    private static String json(ResumeState state) {
        return JSON.writerFor(ResumeState.class).writeValueAsString(state);
    }
}
