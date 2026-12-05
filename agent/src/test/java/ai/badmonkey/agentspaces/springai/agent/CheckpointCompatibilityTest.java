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

import org.junit.jupiter.api.Test;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import static org.assertj.core.api.Assertions.assertThat;

/** §3.9, decision 4: fingerprints, version ranges and the resume point. */
class CheckpointCompatibilityTest {

    public record Disruption(String trip) {
    }

    public record Option(String trip, String carrier) {
    }

    public record Quote(String trip, int price) {
    }

    /** triage (Disruption -> Disruption), then a step named {@code second} producing {@code secondOut}. */
    private static Agent<Disruption, Option> agent(String second, Class<?> secondOut) {
        Graph<Disruption, Option> graph = Graph.builder().inputType(Disruption.class).outputType(Option.class)
                .build(g -> {
                    Node<Disruption, Disruption> triage = Node.builder("triage").inputType(Disruption.class)
                            .outputType(Disruption.class).action(d -> d).build();
                    if (secondOut == Option.class) {
                        Node<Disruption, Option> next = Node.builder(second).inputType(Disruption.class)
                                .outputType(Option.class).action(d -> new Option(d.trip(), "rail")).build();
                        g.edge(g.start, triage);
                        g.edge(triage, next);
                        g.edge(next, g.end);
                    } else {
                        Node<Disruption, Quote> quote = Node.builder(second).inputType(Disruption.class)
                                .outputType(Quote.class).action(d -> new Quote(d.trip(), 1)).build();
                        Node<Quote, Option> pick = Node.builder("pick").inputType(Quote.class).outputType(Option.class)
                                .action(q -> new Option(q.trip(), "rail")).build();
                        g.edge(g.start, triage);
                        g.edge(triage, quote);
                        g.edge(quote, pick);
                        g.edge(pick, g.end);
                    }
                });
        return GraphAgent.builder(graph).name("desk").build();
    }

    private static AgentCheckpoint checkpoint(String fingerprint, String version, String path, String schema) {
        return new AgentCheckpoint("desk:e", "desk", 1, 1, fingerprint, version, path, schema, "saa/0.8.0;jackson3-json",
                AgentCheckpoint.ACTIVE, new byte[0], 0L);
    }

    @Test
    void theFingerprintIsStableAndFollowsTheGraphsShape() {
        String a = CheckpointCompatibility.fingerprint(agent("rebook", Option.class), "0.8.0");
        assertThat(CheckpointCompatibility.fingerprint(agent("rebook", Option.class), "0.8.0")).isEqualTo(a);
        assertThat(CheckpointCompatibility.fingerprint(agent("reroute", Option.class), "0.8.0")).isNotEqualTo(a);
        assertThat(CheckpointCompatibility.fingerprint(agent("rebook", Quote.class), "0.8.0")).isNotEqualTo(a);
        assertThat(CheckpointCompatibility.fingerprint(agent("rebook", Option.class), "0.8.1")).isNotEqualTo(a);
    }

    @Test
    void versionsCompareByMajorMinorAndPatch() {
        assertThat(CheckpointCompatibility.compare("1.10.0", "1.9.3")).isPositive();
        assertThat(CheckpointCompatibility.compare("2.0.0", "2.0.0-rc.1")).isZero();
        assertThat(CheckpointCompatibility.compare("1.0", "1.0.1")).isNegative();
    }

    @Test
    void theSameFingerprintResumesWhateverTheVersions() {
        CheckpointCompatibility local = new CheckpointCompatibility("desk", agent("rebook", Option.class), "9.0.0",
                "9.0.0", "0.8.0");
        assertThat(local.refuse(checkpoint(local.fingerprint(), "1.0.0", "", ""))).isEmpty();
    }

    @Test
    void aNewerMinorBuildResumesAnOlderCheckpointAtAStepItStillHas() {
        CheckpointCompatibility older = new CheckpointCompatibility("desk", agent("rebook", Option.class), "1.0.0",
                "1.0.0", "0.8.0");
        CheckpointCompatibility newer = new CheckpointCompatibility("desk", agent("reroute", Option.class), "1.1.0",
                "1.0.0", "0.8.0");
        String path = "run/desk/triage";
        assertThat(newer.refuse(checkpoint(older.fingerprint(), "1.0.0", path, older.schemaOf(path)))).isEmpty();
    }

    @Test
    void aBuildRefusesCheckpointsOutsideItsVersionRange() {
        CheckpointCompatibility two = new CheckpointCompatibility("desk", agent("rebook", Option.class), "2.0.0",
                "2.0.0", "0.8.0");
        assertThat(two.refuse(checkpoint("other", "1.4.0", "", ""))).get().asString().contains("older");
        CheckpointCompatibility one = new CheckpointCompatibility("desk", agent("rebook", Option.class), "1.4.0",
                "1.0.0", "0.8.0");
        assertThat(one.refuse(checkpoint("other", "1.5.0", "", ""))).get().asString().contains("newer");
    }

    @Test
    void aDeclaredCompatibleBuildStillRefusesAMissingOrChangedResumeStep() {
        CheckpointCompatibility local = new CheckpointCompatibility("desk", agent("rebook", Quote.class), "1.1.0",
                "1.0.0", "0.8.0");
        assertThat(local.refuse(checkpoint("other", "1.0.0", "run/desk/gone", "x.Y"))).get().asString()
                .contains("not in this build's graph");
        assertThat(local.refuse(checkpoint("other", "1.0.0", "run/desk/rebook", Option.class.getTypeName()))).get()
                .asString().contains("returns").contains(Quote.class.getTypeName());
    }
}
