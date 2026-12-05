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

import ai.badmonkey.agentspaces.springai.model.wire.WireOptions;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Provider extras (srad/agentspaces-springai-agent.md §3.11, SAA-P-01 to P-03, SAA-Q-SEC-08): what a caller sets
 * reaches {@code WireOptions.extra}, and a server applies only the keys it accepts, never a credential or redirect
 * key.
 */
class ModelServerExtrasTest {

    private static final Map<String, Object> NO_THINKING = Map.of("enable_thinking", false);

    @Test
    void aCallersExtrasReachTheWireFromFleetOptionsOrAProvidersExtraBody() {
        WireOptions fleet = WireMapping.toWire(FleetChatOptions.builder().model("qwen3")
                .extra("chat_template_kwargs", NO_THINKING).extra("mode", "fast").build());
        assertThat(fleet.extra()).containsEntry("chat_template_kwargs", "{\"enable_thinking\":false}")
                .containsEntry("mode", "fast");

        WireOptions openAi = WireMapping.toWire(OpenAiChatOptions.builder().model("qwen3")
                .extraBody(Map.of("chat_template_kwargs", NO_THINKING)).build());
        assertThat(openAi.extra()).containsEntry("chat_template_kwargs", "{\"enable_thinking\":false}");

        assertThat(ProviderExtras.decode(fleet.extra())).containsEntry("chat_template_kwargs", NO_THINKING)
                .containsEntry("mode", "fast");
    }

    @Test
    void aChatClientMergesTheCallersProviderOptionsIntoTheFleetsOwn() {
        AtomicReference<ChatOptions> seen = new AtomicReference<>();
        ChatModel fleetLike = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                seen.set(prompt.getOptions());
                return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
            }

            @Override
            public ChatOptions getOptions() {
                return FleetChatOptions.builder().build();
            }
        };

        ChatClient.create(fleetLike).prompt().options(OpenAiChatOptions.builder()
                .extraBody(Map.of("chat_template_kwargs", NO_THINKING))).user("hi").call().content();

        assertThat(ProviderExtras.read(seen.get())).containsEntry("chat_template_kwargs", NO_THINKING);
    }

    @Test
    void theServerSetsAcceptedExtrasOnTheProvidersExtraBodyOverItsDefaults() {
        OpenAiChatOptions defaults = OpenAiChatOptions.builder().model("qwen3")
                .extraBody(Map.of("top_k_sampler", "on", "chat_template_kwargs", Map.of("enable_thinking", true)))
                .build();
        ProviderExtras.Policy policy = new ProviderExtras.Policy(Map.of("qwen3", List.of("chat_template_kwargs")),
                Map.of());

        Map<String, Object> extras = policy.resolve("qwen3",
                Map.of("chat_template_kwargs", "{\"enable_thinking\":false}"));
        ChatOptions options = WireMapping.forProvider(defaults,
                WireMapping.fromWire(null, "qwen3", List.of()), extras);

        assertThat(options).isInstanceOf(OpenAiChatOptions.class);
        assertThat(((OpenAiChatOptions) options).getExtraBody())
                .containsEntry("chat_template_kwargs", NO_THINKING).containsEntry("top_k_sampler", "on");
    }

    @Test
    void aModelWithGenericOptionsGetsTheExtrasOnFleetOptions() {
        ChatOptions options = WireMapping.forProvider(ToolCallingChatOptions.builder().build(),
                WireMapping.fromWire(null, "m", List.of()), Map.of("seed", 7));

        assertThat(options).isInstanceOfSatisfying(FleetChatOptions.class,
                f -> assertThat(f.getExtra()).containsEntry("seed", 7));
    }

    @Test
    void defaultsApplyAndARequestOverridesThemKeyByKey() {
        ProviderExtras.Policy policy = new ProviderExtras.Policy(Map.of(),
                Map.of("qwen3", Map.of("chat_template_kwargs", "{\"enable_thinking\":false}", "seed", "1")));

        assertThat(policy.resolve("qwen3", Map.of())).containsEntry("chat_template_kwargs", NO_THINKING)
                .containsEntry("seed", 1);
        assertThat(policy.resolve("qwen3", Map.of("seed", "2"))).containsEntry("seed", 2);
        assertThat(policy.resolve("other", Map.of())).isEmpty();
    }

    @Test
    void aKeyTheModelDoesNotAcceptFailsTheRequestNamingIt() {
        ProviderExtras.Policy policy = new ProviderExtras.Policy(Map.of("qwen3", List.of("chat_template_kwargs")),
                Map.of());

        assertThatThrownBy(() -> policy.resolve("qwen3", Map.of("logit_bias", "{}")))
                .isInstanceOf(FleetModelException.class).hasMessageContaining("'logit_bias'")
                .hasMessageContaining("qwen3");
        assertThatThrownBy(() -> policy.resolve("gpt", Map.of("chat_template_kwargs", "{}")))
                .isInstanceOf(FleetModelException.class).hasMessageContaining("'chat_template_kwargs'");
    }

    @Test
    void credentialAndRedirectKeysAreRefusedEvenWhenConfigured() {
        ProviderExtras.Policy policy = new ProviderExtras.Policy(
                Map.of("m", List.of("api_key", "base_url", "Authorization", "openai_api_key", "session_token")),
                Map.of());

        for (String key : List.of("api_key", "base_url", "Authorization", "openai_api_key", "session_token")) {
            assertThatThrownBy(() -> policy.resolve("m", Map.of(key, "x")))
                    .as(key).isInstanceOf(FleetModelException.class).hasMessageContaining("refused");
        }
        assertThatThrownBy(() -> new ProviderExtras.Policy(Map.of(), Map.of("m", Map.of("api-key", "x"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void extrasAProviderCannotTakeFailTheCall() {
        // a provider's own options builder whose type has no extra body
        ToolCallingChatOptions.Builder<?> providerBuilder = new ProviderBuilder();
        ChatOptions defaults = new ChatOptions() {
            @Override public String getModel() { return null; }
            @Override public Double getFrequencyPenalty() { return null; }
            @Override public Integer getMaxTokens() { return null; }
            @Override public Double getPresencePenalty() { return null; }
            @Override public List<String> getStopSequences() { return null; }
            @Override public Double getTemperature() { return null; }
            @Override public Integer getTopK() { return null; }
            @Override public Double getTopP() { return null; }
            @Override public ChatOptions.Builder<?> mutate() { return providerBuilder; }
        };

        assertThatThrownBy(() -> WireMapping.forProvider(defaults, WireMapping.fromWire(null, "m", List.of()),
                Map.of("seed", 7))).isInstanceOf(FleetModelException.class).hasMessageContaining("seed");
    }

    /** A provider's options builder with no extra body. */
    static final class ProviderBuilder
            extends org.springframework.ai.model.tool.DefaultToolCallingChatOptions.Builder<ProviderBuilder> {
    }
}
