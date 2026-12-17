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
package ai.badmonkey.agentspaces.springai.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Every {@code agentspaces.springai.*} property, as immutable records bound by
 * constructor. Each nested record is one feature; each validates itself in its
 * compact constructor, so a misconfiguration fails at startup with the name of
 * the property.
 *
 * @param group          the group this project works in; empty for the first
 *                       group under {@code agentspaces.groups}
 * @param tools          F1, fleet tools
 * @param discoveryTools F2, discovery and data tools
 * @param capabilityTools F9, vote and aggregate tools
 * @param takeLease      F3, the take-lease advisor
 * @param memory         F3, space-backed chat memory
 * @param modelClient    F4, the calling side of model access
 * @param modelServer    F4, the serving side of model access
 * @param embedder       F5, the embedder semantic discovery uses
 * @param usage          F6, fleet-wide usage
 * @param mcp            F7, MCP export
 * @param vectorStore    F8, the application's {@code VectorStore} as a fleet data asset
 */
@ConfigurationProperties("agentspaces.springai")
public record AgentSpacesSpringAiProperties(
        @DefaultValue("") String group,
        @DefaultValue Tools tools,
        @DefaultValue DiscoveryTools discoveryTools,
        @DefaultValue CapabilityTools capabilityTools,
        @DefaultValue TakeLease takeLease,
        @DefaultValue Memory memory,
        @DefaultValue ModelClient modelClient,
        @DefaultValue ModelServer modelServer,
        @DefaultValue Embedder embedder,
        @DefaultValue Usage usage,
        @DefaultValue Mcp mcp,
        @DefaultValue VectorStore vectorStore) {

    /** The defaults, for code that builds components without a Spring context. */
    public static AgentSpacesSpringAiProperties defaults() {
        return new AgentSpacesSpringAiProperties("", Tools.defaults(), DiscoveryTools.defaults(),
                CapabilityTools.defaults(), TakeLease.defaults(), Memory.defaults(), ModelClient.defaults(),
                ModelServer.defaults(), Embedder.defaults(), Usage.defaults(), Mcp.defaults(),
                VectorStore.defaults());
    }

    /** What a fleet tool call does when no result arrives in time. */
    public enum OnTimeout {
        /** Return a tool result that tells the model the fleet produced nothing in time. */
        RESULT,
        /** Raise a {@code ToolExecutionException}. */
        THROW
    }

    /**
     * F1: the fleet's AgentCards as tools.
     *
     * @param enabled         register the provider
     * @param prefix          tool-name prefix
     * @param includeAgents   agent local names or AgentIds to include; empty includes all
     * @param excludeAgents   agent local names or AgentIds to exclude
     * @param requireAttested only cards that carry the agent's own key become tools
     * @param timeout         how long one fleet tool call waits
     * @param onTimeout       what a timeout returns
     * @param refreshInterval how often the tool set is diffed for change events
     * @param cacheTtl        how long a tool-set snapshot serves requests
     */
    public record Tools(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("fleet_") String prefix,
            @DefaultValue List<String> includeAgents,
            @DefaultValue List<String> excludeAgents,
            @DefaultValue("false") boolean requireAttested,
            @DefaultValue("30s") Duration timeout,
            @DefaultValue("result") OnTimeout onTimeout,
            @DefaultValue("5s") Duration refreshInterval,
            @DefaultValue("1s") Duration cacheTtl) {

        /** Validates the values. */
        public Tools {
            includeAgents = List.copyOf(includeAgents);
            excludeAgents = List.copyOf(excludeAgents);
            positive(timeout, "agentspaces.springai.tools.timeout");
            positive(refreshInterval, "agentspaces.springai.tools.refresh-interval");
            if (cacheTtl.isNegative()) {
                throw new IllegalArgumentException("agentspaces.springai.tools.cache-ttl must not be negative");
            }
            if (!prefix.matches("[A-Za-z0-9_-]*")) {
                throw new IllegalArgumentException("agentspaces.springai.tools.prefix may use only"
                        + " letters, digits, '_' and '-': " + prefix);
            }
        }

        static Tools defaults() {
            return new Tools(true, "fleet_", List.of(), List.of(), false, Duration.ofSeconds(30),
                    OnTimeout.RESULT, Duration.ofSeconds(5), Duration.ofSeconds(1));
        }
    }

    /**
     * F2: tools that reason about the fleet itself. Each is enabled separately.
     *
     * @param agents         register {@code find_fleet_agents}
     * @param assets         register {@code list_fleet_assets}
     * @param data           register {@code fetch_fleet_data}
     * @param dataSpace      the space data queries travel through
     * @param timeout        how long a remote discovery query or data fetch waits
     * @param maxResultChars cap on the text any of these tools returns to the model
     * @param checkSchemas   check the typed results {@code fetch_fleet_data} reads against their schema cards (on by
     *                       default, srad/a2ui-remix.md §6.8, Phase C decision 2): a result whose issuer, declaration or
     *                       digest does not hold is refused, and an item that fails its schema is left out; false returns
     *                       them as they came
     */
    public record DiscoveryTools(
            @DefaultValue("false") boolean agents,
            @DefaultValue("false") boolean assets,
            @DefaultValue("false") boolean data,
            @DefaultValue("data") String dataSpace,
            @DefaultValue("10s") Duration timeout,
            @DefaultValue("20000") int maxResultChars,
            @DefaultValue("true") boolean checkSchemas) {

        /** Validates the values. */
        public DiscoveryTools {
            positive(timeout, "agentspaces.springai.discovery-tools.timeout");
            if (maxResultChars < 256) {
                throw new IllegalArgumentException(
                        "agentspaces.springai.discovery-tools.max-result-chars must be at least 256");
            }
        }

        static DiscoveryTools defaults() {
            return new DiscoveryTools(false, false, false, "data", Duration.ofSeconds(10), 20_000, true);
        }
    }

    /**
     * F9: tools that let a model take part in the fleet's capabilities. Each
     * family is enabled separately.
     *
     * @param vote          register {@code propose_vote}, {@code cast_ballot},
     *                      {@code read_tally}, and {@code read_decision}
     * @param aggregate     register {@code contribute} and {@code read_estimate}
     * @param content       register {@code publish_content}, {@code fetch_content}, {@code read_content},
     *                      {@code describe_content}, and {@code list_content} ({@code agentspaces.content.enabled})
     * @param pdt           register {@code pdt_read}, {@code pdt_assoc}, and {@code pdt_history} over the
     *                      persistent trees ({@code agentspaces.pdt.enabled}; srad/agentspaces-pdt.md PD-C-09),
     *                      and {@code pdt_pin} and {@code pdt_store_status} on the content stores (PDT 2 phase 7,
     *                      P2-C-04)
     * @param ballotLease   the lease of the proposals and ballots the tools write
     * @param settleTimeout how long {@code read_estimate} waits for an estimate to settle
     * @param fetchTimeout  how long {@code fetch_content} waits for an artifact
     */
    public record CapabilityTools(
            @DefaultValue("false") boolean vote,
            @DefaultValue("false") boolean aggregate,
            @DefaultValue("false") boolean content,
            @DefaultValue("false") boolean pdt,
            @DefaultValue("1h") Duration ballotLease,
            @DefaultValue("10s") Duration settleTimeout,
            @DefaultValue("10m") Duration fetchTimeout) {

        /** Validates the values. */
        public CapabilityTools {
            positive(ballotLease, "agentspaces.springai.capability-tools.ballot-lease");
            positive(settleTimeout, "agentspaces.springai.capability-tools.settle-timeout");
            positive(fetchTimeout, "agentspaces.springai.capability-tools.fetch-timeout");
        }

        static CapabilityTools defaults() {
            return new CapabilityTools(false, false, false, false, Duration.ofHours(1), Duration.ofSeconds(10),
                    Duration.ofMinutes(10));
        }

        /** Whether any family is on. */
        public boolean any() {
            return vote || aggregate || content || pdt;
        }
    }

    /**
     * F3: renew the in-flight take lease on every model round-trip.
     *
     * @param enabled              add the advisor to every auto-configured ChatClient
     * @param streamRenewInterval  renewal interval while a streamed response runs
     */
    public record TakeLease(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("30s") Duration streamRenewInterval) {

        /** Validates the values. */
        public TakeLease {
            positive(streamRenewInterval, "agentspaces.springai.take-lease.stream-renew-interval");
        }

        static TakeLease defaults() {
            return new TakeLease(true, Duration.ofSeconds(30));
        }
    }

    /** How a conversation is keyed when the caller names none. */
    public enum ConversationIdMode {
        /** The in-flight task's entry ID: a reassigned task resumes its conversation. */
        TAKE,
        /** The bound agent's ID: one long-running memory per agent. */
        AGENT,
        /** The caller always passes {@code MemoryAdvisor.CONVERSATION_ID}. */
        EXPLICIT
    }

    /**
     * Session memory in a replicated space (srad/agentspaces-springai-agent.md SAA-M-03, after spring-ai-2.md §11.3):
     * Spring AI 2.1's session log, which replaces F3's chat memory in 0.8.0.
     *
     * @param enabled          register the session repository, the session service and the session advisors
     * @param space            the space that holds the sessions
     * @param ttl              a session's time to live; unset, {@code spring.ai.session.time-to-live} when that is set,
     *                         else 24 hours. Also how long entries of a session without an expiry live
     * @param conversationId   the default session key
     * @param maxMessages      deprecated alias of {@code window}, kept for 0.7.0 configurations
     * @param window           the newest events the model sees, widened to whole turns; 0 = the whole active view
     * @param compaction       when and how a long session is compacted
     * @param snapshotFallback read a session with no events from its newest F3 {@code ConversationSnapshot} once, and
     *                         rewrite it as events; removed in 0.9.0
     */
    public record Memory(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("conversations") String space,
            Duration ttl,
            @DefaultValue("take") ConversationIdMode conversationId,
            @Deprecated Integer maxMessages,
            @DefaultValue("20") int window,
            @DefaultValue Compaction compaction,
            @DefaultValue("true") boolean snapshotFallback) {

        /** Validates the values. */
        public Memory {
            if (ttl != null) {
                positive(ttl, "agentspaces.springai.memory.ttl");
            }
            if (maxMessages != null) {
                if (maxMessages < 1) {
                    throw new IllegalArgumentException("agentspaces.springai.memory.max-messages must be positive");
                }
                window = maxMessages;
            }
            if (window < 0) {
                throw new IllegalArgumentException("agentspaces.springai.memory.window must not be negative");
            }
        }

        static Memory defaults() {
            return new Memory(false, "conversations", null, ConversationIdMode.TAKE, null, 20,
                    new Compaction(null, null, false, false), true);
        }
    }

    /**
     * Session compaction: when a session grows past {@code turns} turns, the older ones are replaced by a boundary
     * that keeps the newest {@code keep-turns}, and, with {@code summarize}, a summary the application's chat model
     * writes (the fleet's model when F4 is on).
     *
     * @param turns     compact after this many turns; unset = never
     * @param keepTurns the newest turns a compaction keeps; unset = half of {@code turns}
     * @param summarize summarize the compacted turns with the application's chat model
     * @param async     compact after the reply instead of before it
     */
    public record Compaction(Integer turns, Integer keepTurns, @DefaultValue("false") boolean summarize,
                             @DefaultValue("false") boolean async) {

        /** Validates the values. */
        public Compaction {
            if (turns != null && turns < 1) {
                throw new IllegalArgumentException("agentspaces.springai.memory.compaction.turns must be positive");
            }
            if (keepTurns != null && keepTurns < 1) {
                throw new IllegalArgumentException(
                        "agentspaces.springai.memory.compaction.keep-turns must be positive");
            }
        }
    }

    /** What a streaming caller does when a server dies mid-stream. */
    public enum RestartMode {
        /** End the stream with {@code FleetStreamRestartedException}, carrying the partial text. */
        FAIL,
        /** Emit a restart marker, then the new attempt from its beginning. */
        RESTART
    }

    /**
     * F4, calling side.
     *
     * @param enabled register the {@code fleetChatModel} bean
     * @param space   where requests are written
     * @param model   the model name requests ask for when the prompt names none
     * @param timeout how long one round-trip waits
     * @param stream  streaming behavior
     */
    public record ModelClient(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("model-requests") String space,
            @DefaultValue("") String model,
            @DefaultValue("120s") Duration timeout,
            @DefaultValue Stream stream) {

        /** Validates the values. */
        public ModelClient {
            positive(timeout, "agentspaces.springai.model-client.timeout");
        }

        static ModelClient defaults() {
            return new ModelClient(false, "model-requests", "", Duration.ofSeconds(120), Stream.defaults());
        }

        /**
         * Streaming behavior.
         *
         * @param onRestart what happens when a server dies mid-stream
         */
        public record Stream(@DefaultValue("fail") RestartMode onRestart) {
            static Stream defaults() {
                return new Stream(RestartMode.FAIL);
            }
        }
    }

    /** How model servers divide requests between them. */
    public enum Routing {
        /** LEASE_RACE: a server takes only requests for models it serves. */
        MODEL,
        /** AUCTION: servers bid by price and load; the space runs the AUCTION strategy. */
        PRICE
    }

    /**
     * Provider extras on a model server (srad/agentspaces-springai-agent.md §3.11): request options Spring AI's
     * portable options do not name, such as {@code chat_template_kwargs}. Model names with dots or colons go in
     * brackets: {@code agentspaces.springai.model-server.extras.allowed.[qwen3:8b]=chat_template_kwargs}.
     *
     * @param allowed  model to the extra keys a request may set; a key with a default is accepted too. Credential and
     *                 redirect keys ({@code api_key}, {@code base_url}, any {@code *_key} or {@code *_token}) are
     *                 refused always
     * @param defaults model to the extras applied to every request for it; a non-string value as JSON
     */
    public record Extras(@DefaultValue Map<String, List<String>> allowed,
                         @DefaultValue Map<String, Map<String, String>> defaults) {

        /** Copies the maps. */
        public Extras {
            allowed = Map.copyOf(allowed);
            defaults = Map.copyOf(defaults);
        }
    }

    /**
     * F4, serving side.
     *
     * @param enabled         serve requests with this peer's ChatModel beans
     * @param space           where requests arrive
     * @param models          the model names this peer serves; the first is the default
     * @param routing         by model name or by price
     * @param prices          per-model price per thousand tokens, for price routing
     * @param lease           take lease, renewed while a call runs
     * @param chunkInterval   stream batching: the longest a chunk waits
     * @param chunkMaxDeltas  stream batching: the most deltas one chunk carries
     * @param chunkLease      lease of stream chunk entries
     * @param responseLease   lease of response entries
     * @param concurrency     how many requests this server works at once
     * @param modelBeans      model name to ChatModel bean name, when several providers are present
     * @param extras          provider extras accepted from requests and applied by default, per model
     * @param card            the {@code ModelCard}s this server publishes for its models
     */
    public record ModelServer(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("model-requests") String space,
            @DefaultValue List<String> models,
            @DefaultValue("model") Routing routing,
            @DefaultValue Map<String, Double> prices,
            @DefaultValue("2m") Duration lease,
            @DefaultValue("100ms") Duration chunkInterval,
            @DefaultValue("32") int chunkMaxDeltas,
            @DefaultValue("2m") Duration chunkLease,
            @DefaultValue("10m") Duration responseLease,
            @DefaultValue("4") int concurrency,
            @DefaultValue Map<String, String> modelBeans,
            @DefaultValue Extras extras,
            @DefaultValue Card card) {

        /** Validates the values. */
        @ConstructorBinding
        public ModelServer {
            models = List.copyOf(models);
            prices = Map.copyOf(prices);
            modelBeans = Map.copyOf(modelBeans);
            positive(responseLease, "agentspaces.springai.model-server.response-lease");
            if (concurrency < 1) {
                throw new IllegalArgumentException("agentspaces.springai.model-server.concurrency must be positive");
            }
            positive(lease, "agentspaces.springai.model-server.lease");
            positive(chunkInterval, "agentspaces.springai.model-server.chunk-interval");
            positive(chunkLease, "agentspaces.springai.model-server.chunk-lease");
            if (chunkMaxDeltas < 1) {
                throw new IllegalArgumentException(
                        "agentspaces.springai.model-server.chunk-max-deltas must be positive");
            }
        }

        /** Compatibility constructor without card publication fields. */
        public ModelServer(boolean enabled, String space, List<String> models, Routing routing,
                           Map<String, Double> prices, Duration lease, Duration chunkInterval, int chunkMaxDeltas,
                           Duration chunkLease, Duration responseLease, int concurrency,
                           Map<String, String> modelBeans, Extras extras) {
            this(enabled, space, models, routing, prices, lease, chunkInterval, chunkMaxDeltas, chunkLease,
                    responseLease, concurrency, modelBeans, extras, Card.defaults());
        }

        static ModelServer defaults() {
            return new ModelServer(false, "model-requests", List.of(), Routing.MODEL, Map.of(),
                    Duration.ofMinutes(2), Duration.ofMillis(100), 32, Duration.ofMinutes(2),
                    Duration.ofMinutes(10), 4, Map.of(), new Extras(Map.of(), Map.of()), Card.defaults());
        }
    }

    /**
     * The signed {@code ModelCard}s a model server publishes for its models (SPEC §6.1a.1), so callers find a model by
     * its card. Every served model gets one card with these values; a value nobody configured stays empty rather than
     * claiming something about the model.
     *
     * @param publish  publish a card per served model in the group's discovery
     * @param ttl      the card's lease; the server publishes it again at a third of this
     * @param tasks    the task kinds the models serve, e.g. {@code chat}
     * @param version  the models' version; empty when unknown
     * @param modality the modality, e.g. {@code text}; empty when unknown
     * @param licence  the licence identifier, e.g. {@code Apache-2.0}; empty when unknown
     * @param engine   what serves them: {@code provider}, {@code ollama}, {@code vllm}, ...; empty when unknown
     */
    public record Card(
            @DefaultValue("false") boolean publish,
            @DefaultValue("15m") Duration ttl,
            @DefaultValue("chat") List<String> tasks,
            @DefaultValue("") String version,
            @DefaultValue("") String modality,
            @DefaultValue("") String licence,
            @DefaultValue("") String engine) {

        /** Validates the values. */
        public Card {
            tasks = List.copyOf(tasks);
            positive(ttl, "agentspaces.springai.model-server.card.ttl");
            if (tasks.isEmpty()) {
                throw new IllegalArgumentException("agentspaces.springai.model-server.card.tasks must name a task");
            }
        }

        static Card defaults() {
            return new Card(false, Duration.ofMinutes(15), List.of("chat"), "", "", "", "");
        }
    }

    /** Which embedder semantic discovery uses. */
    public enum EmbedderType {
        /** The deterministic hashing embedder: no model, no dependency. */
        HASHING,
        /** The application's Spring AI EmbeddingModel. */
        SPRING_AI
    }

    /**
     * F5: the embedder behind semantic discovery.
     *
     * @param type         hashing or spring-ai; every peer in a group must agree
     * @param requireMatch send remote queries only to peers advertising the same embedder
     * @param cacheSize    how many advertisement embeddings to cache
     * @param model        the embedding model's name, advertised as the embedder's identity;
     *                     empty for the EmbeddingModel's class name
     */
    public record Embedder(
            @DefaultValue("hashing") EmbedderType type,
            @DefaultValue("true") boolean requireMatch,
            @DefaultValue("4096") int cacheSize,
            @DefaultValue("") String model) {

        /** Validates the values. */
        public Embedder {
            if (cacheSize < 0) {
                throw new IllegalArgumentException("agentspaces.springai.embedder.cache-size must not be negative");
            }
        }

        static Embedder defaults() {
            return new Embedder(EmbedderType.HASHING, true, 4096, "");
        }
    }

    /**
     * F6: fleet-wide token usage.
     *
     * @param enabled      register the observation handler
     * @param metricsSpace also write a ModelUsage entry per call to this space; empty for none
     * @param entryLease      lease of ModelUsage entries
     * @param publishInterval how often this peer republishes its running total per model; the total's
     *                        lease is three intervals, ten seconds at least
     */
    public record Usage(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("") String metricsSpace,
            @DefaultValue("24h") Duration entryLease,
            @DefaultValue("30s") Duration publishInterval) {

        /** Validates the values. */
        public Usage {
            positive(entryLease, "agentspaces.springai.usage.entry-lease");
            positive(publishInterval, "agentspaces.springai.usage.publish-interval");
        }

        static Usage defaults() {
            return new Usage(false, "", Duration.ofHours(24), Duration.ofSeconds(30));
        }
    }

    /**
     * F7: MCP export.
     *
     * @param enabled       keep the MCP server's tools in step with the fleet
     * @param includeAgents  fleet agents the MCP server may expose; empty exposes none
     * @param discoveryTools also expose the enabled F2 discovery tools
     * @param capabilityTools also expose the enabled F9 capability tools
     */
    public record Mcp(
            @DefaultValue("false") boolean enabled,
            @DefaultValue List<String> includeAgents,
            @DefaultValue("false") boolean discoveryTools,
            @DefaultValue("false") boolean capabilityTools) {

        /** Copies the list. */
        public Mcp {
            includeAgents = List.copyOf(includeAgents);
        }

        static Mcp defaults() {
            return new Mcp(false, List.of(), false, false);
        }
    }

    /**
     * F8: the application's {@code VectorStore} served to the fleet as a data
     * asset, through the connector SDK.
     *
     * @param enabled     serve the store
     * @param space       the data space queries and results flow through
     * @param asset       the asset's name, as agents fetch it
     * @param description what the store holds, for discovery by meaning
     * @param freshness   how long an answer stays valid in the space
     */
    public record VectorStore(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("data") String space,
            @DefaultValue("knowledge-base") String asset,
            @DefaultValue("The application's knowledge base") String description,
            @DefaultValue("5m") Duration freshness) {

        /** Validates. */
        public VectorStore {
            if (space == null || space.isBlank()) {
                throw new IllegalArgumentException("agentspaces.springai.vector-store.space must not be blank");
            }
            if (asset == null || asset.isBlank()) {
                throw new IllegalArgumentException("agentspaces.springai.vector-store.asset must not be blank");
            }
            positive(freshness, "agentspaces.springai.vector-store.freshness");
        }

        static VectorStore defaults() {
            return new VectorStore(false, "data", "knowledge-base", "The application's knowledge base",
                    Duration.ofMinutes(5));
        }
    }

    private static void positive(Duration value, String property) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(property + " must be a positive duration");
        }
    }
}
