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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Provider extras across the fleet model service (srad/agentspaces-springai-agent.md §3.11, SAA-P-01 to P-03):
 * provider options Spring AI's portable {@code ChatOptions} do not name, such as Qwen3's {@code chat_template_kwargs}.
 *
 * <p>On the wire ({@code WireOptions.extra}) a string value travels as itself and any other value JSON-encoded. A
 * reader decodes a value that parses as a JSON object, array, number, boolean or null, and keeps any other value as a
 * string; so a string that looks like a number arrives as a number.
 *
 * <p>The serving side takes a request's extras only for the keys its {@link Policy} accepts for the model, and never
 * a key that could carry a credential or redirect the provider.
 */
public final class ProviderExtras {

    private static final JsonMapper JSON = JsonMapper.shared();

    /** Keys refused from any request, whatever the configuration says. */
    public static final Set<String> REFUSED = Set.of("api_key", "apikey", "authorization", "base_url", "baseurl",
            "url", "endpoint", "headers", "extra_headers", "proxy", "password", "secret");

    private ProviderExtras() {
    }

    /**
     * Whether a key is refused always: a credential or redirect key, or any key ending in {@code _key},
     * {@code _token}, {@code _secret} or {@code _url}.
     *
     * @param key the key
     * @return true when the key may never come from a request
     */
    public static boolean refused(String key) {
        String k = key.toLowerCase(Locale.ROOT).replace('-', '_');
        return REFUSED.contains(k) || k.endsWith("_key") || k.endsWith("_token") || k.endsWith("_secret")
                || k.endsWith("_url");
    }

    /**
     * The extras some chat options carry: a {@link FleetChatOptions}'s, or a provider's extra body (any options type
     * with a {@code getExtraBody()} map, such as {@code OpenAiChatOptions}).
     *
     * @param options the options, or null
     * @return the extras by key; empty when none
     */
    public static Map<String, Object> read(ChatOptions options) {
        if (options instanceof FleetChatOptions fleet) {
            return fleet.getExtra();
        }
        if (options == null) {
            return Map.of();
        }
        try {
            Method getter = options.getClass().getMethod("getExtraBody");
            if (getter.invoke(options) instanceof Map<?, ?> body) {
                Map<String, Object> out = new LinkedHashMap<>();
                body.forEach((key, value) -> {
                    if (key != null && value != null) {
                        out.put(key.toString(), value);
                    }
                });
                return out;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // no extra body on this options type
        }
        return Map.of();
    }

    /**
     * Encodes extras for {@code WireOptions.extra}.
     *
     * @param extras the extras
     * @return the wire form
     */
    public static Map<String, String> encode(Map<String, ?> extras) {
        Map<String, String> out = new LinkedHashMap<>();
        extras.forEach((key, value) -> out.put(key, value instanceof String text ? text : JSON.writeValueAsString(value)));
        return out;
    }

    /**
     * Decodes extras from {@code WireOptions.extra}.
     *
     * @param extras the wire form
     * @return the values
     */
    public static Map<String, Object> decode(Map<String, String> extras) {
        Map<String, Object> out = new LinkedHashMap<>();
        extras.forEach((key, value) -> {
            Object decoded = decode(value);
            if (decoded != null) {
                out.put(key, decoded);
            }
        });
        return out;
    }

    private static Object decode(String value) {
        try {
            JsonNode node = JSON.readTree(value);
            if (node == null || node.isMissingNode() || node.isString()) {
                return value;
            }
            return node.isNull() ? null : JSON.treeToValue(node, Object.class);
        } catch (JacksonException e) {
            return value;
        }
    }

    /**
     * Sets extras on a provider's options builder through its {@code extraBody(Map)}, over the extra body its
     * defaults already carry.
     *
     * @param builder  the provider's options builder
     * @param defaults the provider's default options, whose extra body the request's extras override key by key
     * @param extras   the decoded extras
     * @return true when the builder took them; false when the provider has no extra body
     */
    public static boolean apply(ChatOptions.Builder<?> builder, ChatOptions defaults, Map<String, Object> extras) {
        if (extras.isEmpty()) {
            return true;
        }
        if (builder instanceof FleetChatOptions.Builder<?> fleet) {
            fleet.extra(extras);
            return true;
        }
        try {
            Method setter = builder.getClass().getMethod("extraBody", Map.class);
            Map<String, Object> merged = new LinkedHashMap<>(read(defaults));
            merged.putAll(extras);
            setter.invoke(builder, merged);
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /**
     * Which request extras a model server accepts, and the extras it applies to every request, per model
     * ({@code agentspaces.springai.model-server.extras.*}).
     *
     * @param allowed  model to the keys a request may set; a default's key is accepted too
     * @param defaults model to the extras applied to every request for it, in the wire form
     */
    public record Policy(Map<String, List<String>> allowed, Map<String, Map<String, String>> defaults) {

        /** No extras accepted, none applied. */
        public static final Policy NONE = new Policy(Map.of(), Map.of());

        /** Copies the maps, and refuses a default that names a refused key. */
        public Policy {
            allowed = allowed == null ? Map.of() : Map.copyOf(allowed);
            defaults = defaults == null ? Map.of() : Map.copyOf(defaults);
            defaults.forEach((model, extras) -> extras.keySet().forEach(key -> {
                if (refused(key)) {
                    throw new IllegalArgumentException("agentspaces.springai.model-server.extras.defaults." + model
                            + "." + key + ": a credential or redirect key cannot be a provider extra");
                }
            }));
        }

        /**
         * The extras to apply to one request: the model's defaults, overridden key by key by the request's.
         *
         * @param model     the model called
         * @param requested the request's extras, in the wire form
         * @return the extras, decoded
         * @throws FleetModelException naming the first key not accepted
         */
        public Map<String, Object> resolve(String model, Map<String, String> requested) {
            Map<String, String> modelDefaults = defaults.getOrDefault(model, Map.of());
            Set<String> accepted = new TreeSet<>(allowed.getOrDefault(model, List.of()));
            accepted.addAll(modelDefaults.keySet());
            for (String key : new TreeSet<>(requested.keySet())) {
                if (refused(key)) {
                    throw new FleetModelException("provider extra '" + key + "' is refused: credential and"
                            + " redirect keys never come from a request");
                }
                if (!accepted.contains(key)) {
                    throw new FleetModelException("provider extra '" + key + "' is not accepted for model '" + model
                            + "' (agentspaces.springai.model-server.extras.allowed." + model + ")");
                }
            }
            Map<String, String> merged = new LinkedHashMap<>(modelDefaults);
            merged.putAll(requested);
            return decode(merged);
        }
    }
}
