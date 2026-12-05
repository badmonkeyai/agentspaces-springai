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

import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool-calling chat options plus provider extras: the options a {@link FleetChatModel} reports, so a
 * {@code ChatClient} merges a caller's extras into the request instead of dropping them
 * (srad/agentspaces-springai-agent.md §3.11, SAA-P-02). Spring AI's portable options name no extras; a provider's
 * own options carry them, for example {@code OpenAiChatOptions.extraBody}. Merged with those options, this builder
 * takes their extra body too, so either way works:
 *
 * <pre>{@code
 * chat.prompt().options(FleetChatOptions.builder()
 *         .extra("chat_template_kwargs", Map.of("enable_thinking", false)))
 *     .user("Answer in one line").call().content();
 * }</pre>
 *
 * <p>The extras travel in {@code WireOptions.extra}, and the serving peer applies only the keys it accepts for the
 * model ({@code agentspaces.springai.model-server.extras.allowed}).
 */
public class FleetChatOptions extends DefaultToolCallingChatOptions {

    private final Map<String, Object> extra;

    /** Creates the options; use {@link #builder()}. */
    protected FleetChatOptions(List<ToolCallback> toolCallbacks, Map<String, Object> toolContext, String model,
                               Double frequencyPenalty, Integer maxTokens, Double presencePenalty,
                               List<String> stopSequences, Double temperature, Integer topK, Double topP,
                               Map<String, Object> extra) {
        super(toolCallbacks, toolContext, model, frequencyPenalty, maxTokens, presencePenalty, stopSequences,
                temperature, topK, topP);
        this.extra = Map.copyOf(extra);
    }

    /** The provider extras, by key; never null. */
    public Map<String, Object> getExtra() {
        return extra;
    }

    /** A new builder. */
    public static Builder<?> builder() {
        return new Builder<>();
    }

    @Override
    public ToolCallingChatOptions.Builder<?> mutate() {
        Builder<?> builder = new Builder<>();
        builder.model(getModel()).frequencyPenalty(getFrequencyPenalty()).maxTokens(getMaxTokens())
                .presencePenalty(getPresencePenalty()).stopSequences(getStopSequences())
                .temperature(getTemperature()).topK(getTopK()).topP(getTopP())
                .toolCallbacks(getToolCallbacks()).toolContext(getToolContext());
        builder.extra.putAll(extra);
        return builder;
    }

    @Override
    public boolean equals(Object o) {
        return super.equals(o) && extra.equals(((FleetChatOptions) o).extra);
    }

    @Override
    public int hashCode() {
        return 31 * super.hashCode() + extra.hashCode();
    }

    /**
     * Builds {@link FleetChatOptions}.
     *
     * @param <B> the builder's own type
     */
    public static class Builder<B extends Builder<B>> extends DefaultToolCallingChatOptions.Builder<B> {

        private final Map<String, Object> extra = new LinkedHashMap<>();

        /**
         * Adds one provider extra; a non-string value travels JSON-encoded.
         *
         * @param key   the provider's option name, for example {@code chat_template_kwargs}
         * @param value the value, or null to remove the key
         * @return this builder
         */
        public B extra(String key, Object value) {
            if (value == null) {
                extra.remove(key);
            } else {
                extra.put(key, value);
            }
            return self();
        }

        /**
         * Adds provider extras.
         *
         * @param extras the extras by key
         * @return this builder
         */
        public B extra(Map<String, ?> extras) {
            if (extras != null) {
                extras.forEach(this::extra);
            }
            return self();
        }

        /** Also takes the other builder's extras: a fleet builder's, or a provider's extra body. */
        @Override
        public B combineWith(ChatOptions.Builder<?> other) {
            super.combineWith(other);
            if (other instanceof Builder<?> fleet) {
                extra.putAll(fleet.extra);
            } else if (other != null) {
                extra.putAll(ProviderExtras.read(other.build()));
            }
            return self();
        }

        @Override
        public FleetChatOptions build() {
            return new FleetChatOptions(this.toolCallbacks, this.toolContext, this.model, this.frequencyPenalty,
                    this.maxTokens, this.presencePenalty, this.stopSequences, this.temperature, this.topK, this.topP,
                    extra);
        }
    }
}
