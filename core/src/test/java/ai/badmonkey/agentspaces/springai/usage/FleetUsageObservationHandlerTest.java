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
package ai.badmonkey.agentspaces.springai.usage;

import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.springai.model.wire.ModelUsage;
import ai.badmonkey.agentspaces.springai.support.FakeTake;
import ai.badmonkey.agentspaces.springai.support.ObservedChatModel;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class FleetUsageObservationHandlerTest {

    @Test
    void everyObservedModelCallIsRecordedAndAttributedToTheWorkersAgent() {
        List<ModelUsage> recorded = new CopyOnWriteArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new FleetUsageObservationHandler(recorded::add, "peer:z1"));
        ObservedChatModel model = new ObservedChatModel(registry, "gpt-test", 10, 5);

        model.call(new Prompt("unattributed"));
        FakeTake take = new FakeTake();
        TakeContext worker = take.context("researcher");
        TakeContext.bind(worker);
        try {
            model.call(new Prompt("attributed"));
        } finally {
            TakeContext.unbind();
        }

        assertThat(recorded).hasSize(2);
        ModelUsage first = recorded.get(0);
        assertThat(first.model()).isEqualTo("gpt-test");
        assertThat(first.provider()).isEqualTo("scripted");
        assertThat(first.promptTokens()).isEqualTo(10);
        assertThat(first.completionTokens()).isEqualTo(5);
        assertThat(first.totalTokens()).isEqualTo(15);
        assertThat(first.agent()).isEmpty();
        assertThat(first.peer()).isEqualTo("peer:z1");
        assertThat(first.run()).isEmpty();
        assertThat(first.responseId()).isEqualTo("resp-test");
        assertThat(first.durationMillis()).isNotNegative();
        assertThat(recorded.get(1).agent()).isEqualTo(worker.agent().encoded());
        assertThat(recorded.get(1).run()).isEqualTo("researcher:" + worker.entryId());
    }

    @Test
    void theRequestedModelThePromptCacheAndTheRequesterAreRecorded() {
        // srad/agentspaces-springai-agent.md §10.5: what a gateway was asked for against what answered, the cached
        // share of the input, and the requester a fleet model call is served for.
        List<ModelUsage> recorded = new CopyOnWriteArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new FleetUsageObservationHandler(recorded::add, "peer:z1"));
        ObservedChatModel model = new ObservedChatModel(registry, "gemma4-26b", 100, 20).cached(64, 16);
        Prompt prompt = new Prompt("route me", org.springframework.ai.chat.prompt.ChatOptions.builder()
                .model("qwen3.8-27b").build());

        UsageAttribution.forRequester("peer-c/desk", () -> model.call(prompt));

        assertThat(recorded).singleElement().satisfies(u -> {
            assertThat(u.model()).isEqualTo("gemma4-26b");
            assertThat(u.requestedModel()).isEqualTo("qwen3.8-27b");
            assertThat(u.cacheReadTokens()).isEqualTo(64);
            assertThat(u.cacheWriteTokens()).isEqualTo(16);
            assertThat(u.requester()).isEqualTo("peer-c/desk");
        });
        assertThat(UsageAttribution.requester()).isEmpty(); // unbound after the call
    }

    @Test
    void aServedFleetCallCountsUnderTheCallersRunNotTheServersTake() {
        // srad/springai-callback-updates.md D11: ModelRequest.run, bound by the model server around its provider call,
        // wins over the server's own take, so a run's calls count together whichever replica made them.
        List<ModelUsage> recorded = new CopyOnWriteArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new FleetUsageObservationHandler(recorded::add, "peer:z1"));
        ObservedChatModel model = new ObservedChatModel(registry, "gpt-test", 10, 5);
        TakeContext server = new FakeTake().context("model-server");
        TakeContext.bind(server);
        try {
            UsageAttribution.forRequest("peer:desk-b", "model-desk:e-1", () -> model.call(new Prompt("served")));
            model.call(new Prompt("the server's own call"));
        } finally {
            TakeContext.unbind();
        }
        assertThat(recorded).extracting(ModelUsage::run)
                .containsExactly("model-desk:e-1", "model-server:" + server.entryId());
        assertThat(recorded.get(0).requester()).isEqualTo("peer:desk-b");
        assertThat(UsageAttribution.run()).isEmpty();
    }

    @Test
    void aBoundRunWinsOverTheTakeAResumedRunHolds() {
        // a served run resumed after an interrupt holds its answer's take; the run it binds names its calls
        TakeContext answer = new FakeTake().context("model-desk");
        TakeContext.bind(answer);
        try {
            assertThat(UsageAttribution.callerRun()).isEqualTo("model-desk:" + answer.entryId());
            assertThat(UsageAttribution.forRun("model-desk:the-ask", UsageAttribution::callerRun))
                    .isEqualTo("model-desk:the-ask");
            assertThat(UsageAttribution.callerRun()).isEqualTo("model-desk:" + answer.entryId());
        } finally {
            TakeContext.unbind();
        }
    }

    @Test
    void aCallerInATakeNamesItsRun() {
        assertThat(UsageAttribution.takeRun()).isEmpty();
        TakeContext desk = new FakeTake().context("model-desk");
        TakeContext.bind(desk);
        try {
            assertThat(UsageAttribution.takeRun()).isEqualTo("model-desk:" + desk.entryId());
        } finally {
            TakeContext.unbind();
        }
    }

    @Test
    void theDefaultSinkCountsPerModelAndAgentAndWritesEntries() {
        LocalSpace metrics = LocalSpace.builder("metrics", PeerIdentity.generate().agent("host")).build();
        try {
            FleetUsage usage = new FleetUsage(metrics, Duration.ofHours(1), Duration.ofSeconds(30),
                    Clock.systemUTC());
            usage.record(new ModelUsage("m1", "p", 1, 2, 3, "a/x", "peer:z1"));
            usage.record(new ModelUsage("m1", "p", 1, 1, 2, "", "peer:z1"));
            usage.record(new ModelUsage("m2", "p", 5, 5, 10, "a/x", "peer:z1"));
            assertThat(usage.localByModel()).containsEntry("m1", 5L).containsEntry("m2", 10L);
            assertThat(usage.localByAgent()).containsEntry("a/x", 13L).containsEntry("(unattributed)", 2L);
            assertThat(metrics.readAll(Template.of(ModelUsage.class), 10)).hasSize(3);
            assertThat(usage.fleetTotal("m1")).as("nothing published, no fleet figure").isEmpty();
            assertThat(new UsagePanel(usage).data().toString()).contains("thisPeerByModel", "m1=5");
        } finally {
            metrics.close();
        }
    }
}
