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
package ai.badmonkey.agentspaces.examples.springai.polyglot;

import ai.badmonkey.agentspaces.langchain4j.LangChain4jFleet;
import ai.badmonkey.agentspaces.langchain4j.LangChain4jSettings;
import ai.badmonkey.agentspaces.langchain4j.memory.SpaceSessionStore;
import ai.badmonkey.agentspaces.runtime.FleetRuntime;
import ai.badmonkey.agentspaces.runtime.PropertiesLoader;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The fleet model service and the session log across every language (srad/model-wire-clients.md MW-08, §5): a Spring
 * AI model server serves {@code thinker}, which signs its thinking, and a LangChain4j peer is Java's client; a Python,
 * a TypeScript, a Ruby and a Rust peer each run {@code model-wire-peer} (§4) and serve {@code <lang>-thinker}. For each
 * language: (1) the peer calls Spring's {@code thinker} and gets its signed reasoning; (2) the peer streams from the next
 * language's thinker; (3) the peer reads a conversation Java wrote, reasoning and signature intact, takes a turn through
 * {@code thinker}, and Java reads the turn back in sequence; (4) Java calls the peer's {@code <lang>-thinker} and gets the
 * peer's reasoning with its payload.
 *
 * <p>Needs Python ({@code $PYTHON}, else {@code /tmp/aspace-venv4/bin/python}), Ruby 3.3+ ({@code $RUBY}, else
 * Homebrew's), Node with {@code agentspaces-typescript} built, and {@code agentspaces-rust}'s {@code model-wire-peer}
 * built. A missing one skips the test, unless {@code -Dpolyglot.required=true}.
 */
class ModelWireAcrossLanguagesTest {

    private static final Path WORKSPACE = Path.of("").toAbsolutePath().getParent().getParent().getParent();
    private static final String PYTHON = System.getenv().getOrDefault("PYTHON", "/tmp/aspace-venv4/bin/python");
    private static final String RUBY = System.getenv().getOrDefault("RUBY", "/opt/homebrew/opt/ruby/bin/ruby");
    private static final Path PY_PEER = WORKSPACE.resolve("agentspaces-python/tools/model_wire_peer.py");
    private static final Path RB_PEER = WORKSPACE.resolve("agentspaces-rb/gems/agentspaces/bin/model-wire-peer");
    private static final Path TS_PEER = WORKSPACE.resolve("agentspaces-typescript/build/demo/model-wire-peer.js");
    private static final Path RS_PEER = WORKSPACE.resolve("agentspaces-rust/target/debug/model-wire-peer");
    private static final String FOUNDING = "model-wire-across-languages-v1";
    private static final String SIGNATURE = ai.badmonkey.agentspaces.langchain4j.model.WireMapping.PAYLOAD_PREFIX + "anthropic.signature";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<Peer> peers = new ArrayList<>();

    /** One peer process: its language, its input, and the JSON lines it printed. */
    private record Peer(String lang, Process process, Writer stdin, BlockingQueue<JsonNode> lines) {
        JsonNode ask(String command, String key, Duration timeout) throws Exception {
            stdin.write(command + "\n");
            stdin.flush();
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                JsonNode line = lines.poll(200, TimeUnit.MILLISECONDS);
                if (line == null) {
                    continue;
                }
                if (line.has("error")) {
                    throw new AssertionError("the " + lang + " peer answered " + command + " with " + line);
                }
                if (line.has(key)) {
                    return line.get(key);
                }
            }
            throw new AssertionError("the " + lang + " peer did not answer " + command + " within " + timeout);
        }
    }

    @AfterEach
    void stopPeers() throws Exception {
        for (Peer peer : peers) {
            try {
                peer.stdin().write("{\"cmd\":\"quit\"}\n");
                peer.stdin().flush();
            } catch (IOException e) {
                // already gone
            }
            if (!peer.process().waitFor(5, TimeUnit.SECONDS)) {
                peer.process().destroyForcibly();
            }
        }
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static Map<String, Object> node(int port, int seed) {
        Map<String, Object> p = new HashMap<>(Map.of("spring.main.web-application-type", "none", "spring.main.banner-mode", "off",
                "agentspaces.security.profile", "dev-local", "agentspaces.bind", "127.0.0.1:" + port,
                "agentspaces.groups[0].name", "model-wire", "agentspaces.groups[0].founding", FOUNDING,
                "agentspaces.groups[0].spaces[0].name", "model-requests", "agentspaces.groups[0].spaces[1].name", "conversations"));
        if (seed > 0) {
            p.put("agentspaces.groups[0].seeds[0]", "127.0.0.1:" + seed);
        }
        return p;
    }

    /** The LangChain4j peer's properties: the group alone, no Spring keys. */
    private static Map<String, Object> runtime(int port, int seed) {
        Map<String, Object> p = node(port, seed);
        p.keySet().removeIf(k -> k.startsWith("spring."));
        return p;
    }

    private static void requirePrerequisites() {
        Map<String, Boolean> present = new LinkedHashMap<>();
        present.put("python", Files.isExecutable(Path.of(PYTHON)) && Files.exists(PY_PEER));
        present.put("ruby", Files.isExecutable(Path.of(RUBY)) && Files.exists(RB_PEER));
        present.put("typescript", Files.exists(TS_PEER));
        present.put("rust", Files.isExecutable(RS_PEER));
        boolean all = present.values().stream().allMatch(Boolean::booleanValue);
        if (Boolean.getBoolean("polyglot.required")) {
            assertThat(present).as("every client's model-wire-peer").allSatisfy((lang, ok) -> assertThat(ok).as(lang).isTrue());
        }
        assumeTrue(all, "a model-wire-peer is missing: " + present);
    }

    private Peer start(String lang, List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(false);
        builder.environment().keySet().removeIf(k -> k.startsWith("ASPACE_"));
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process process = builder.start();
        BlockingQueue<JsonNode> lines = new LinkedBlockingQueue<>();
        Thread.ofVirtual().name(lang + "-peer").start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    System.out.println("  [" + lang + "] " + line);
                    try {
                        JsonNode json = JSON.readTree(line);
                        if (json != null && json.isObject()) {
                            lines.add(json);
                        }
                    } catch (IOException notJson) {
                        // a log line
                    }
                }
            } catch (IOException e) {
                // the process ended
            }
        });
        Peer peer = new Peer(lang, process, new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8), lines);
        peers.add(peer);
        return peer;
    }

    private static JsonNode awaitReady(Peer peer) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode line = peer.lines().poll(200, TimeUnit.MILLISECONDS);
            if (line != null && line.path("ready").asBoolean(false)) {
                return line;
            }
        }
        throw new AssertionError("the " + peer.lang() + " peer was not ready within 90 s");
    }

    private static String command(String cmd, Map<String, String> fields) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("cmd", cmd);
        m.putAll(fields);
        return JSON.writeValueAsString(m);
    }

    @Test
    @Timeout(600)
    void everyLanguageCallsServesStreamsAndKeepsAConversationWithJava() throws Exception {
        requirePrerequisites();
        int seed = freePort();
        Map<String, Object> server = node(seed, 0);
        server.put("agentspaces.springai.model-server.enabled", "true");
        server.put("agentspaces.springai.model-server.models[0]", "thinker");
        try (ConfigurableApplicationContext models = new SpringApplicationBuilder(MessagePartsAcrossFrameworksTest.ThinkerApp.class)
                .properties(server).run("--embabel.models.default-llm=scripted");
             FleetRuntime java = FleetRuntime.start(PropertiesLoader.flat(runtime(freePort(), seed)))) {
            String seedAddress = "127.0.0.1:" + seed;
            List<Peer> all = List.of(
                    start("python", List.of(PYTHON, PY_PEER.toString(), seedAddress, FOUNDING)),
                    start("typescript", List.of("node", TS_PEER.toString(), seedAddress, FOUNDING)),
                    start("ruby", List.of(RUBY, RB_PEER.toString(), seedAddress, FOUNDING)),
                    start("rust", List.of(RS_PEER.toString(), seedAddress, FOUNDING)));
            for (Peer peer : all) {
                JsonNode ready = awaitReady(peer);
                assertThat(ready.path("lang").asText()).isEqualTo(peer.lang());
            }
            LangChain4jFleet fleet = LangChain4jFleet.builder(java)
                    .modelClient(LangChain4jSettings.ModelClient.of("thinker")).build();
            SpaceSessionStore store = new SpaceSessionStore(java.context().group().space("conversations"), Duration.ofHours(1), 0, "java");

            for (int i = 0; i < all.size(); i++) {
                Peer peer = all.get(i);
                Peer next = all.get((i + 1) % all.size());
                String lang = peer.lang();

                // (1) the peer calls Spring's thinker: the reasoning arrives with its signature
                JsonNode chat = peer.ask(command("chat", Map.of("model", "thinker", "text", "which way?")), "chat", Duration.ofSeconds(90));
                assertThat(chat.path("text").asText()).as(lang).isEqualTo("Take the ICE 578 at 14:05");
                assertThat(chat.path("reasoning").get(0).path("provider").asText()).as(lang).isEqualTo("anthropic");
                assertThat(chat.path("reasoning").get(0).path("data").asText()).as(lang).isEqualTo("sig-PX1");

                // (2) the peer streams from the next language's thinker
                JsonNode stream = peer.ask(command("stream", Map.of("model", next.lang() + "-thinker", "text", "from " + lang)), "stream",
                        Duration.ofSeconds(90));
                assertThat(stream.path("text").asText()).as(lang + " streams from " + next.lang())
                        .isEqualTo(next.lang() + " answers: from " + lang);
                assertThat(stream.path("deltas").asInt()).as(lang).isGreaterThanOrEqualTo(2);

                // (3) a conversation Java wrote: the peer reads it, signature intact, takes a turn, and Java reads it back
                String session = "trip-" + lang;
                AiMessage javaThought = AiMessage.builder().text("Rail, probably").thinking("java weighed it")
                        .attributes(Map.of(SIGNATURE, "sig-java")).build();
                store.updateMessages(session, List.of(UserMessage.from("which way?"), javaThought));
                JsonNode read = null;
                long until = System.nanoTime() + Duration.ofSeconds(60).toNanos();
                while (System.nanoTime() < until) {
                    read = peer.ask(command("read", Map.of("session", session)), "read", Duration.ofSeconds(30));
                    if (read.path("messages").size() >= 2) {
                        break;
                    }
                    Thread.sleep(300);
                }
                assertThat(read.path("messages")).as(lang + " reads Java's conversation").hasSize(2);
                assertThat(read.path("messages").get(1).path("reasoning").get(0).path("data").asText()).as(lang).isEqualTo("sig-java");
                JsonNode turn = peer.ask(command("turn", Map.of("session", session, "model", "thinker", "text", "and after?")), "turn",
                        Duration.ofSeconds(90));
                assertThat(turn.path("text").asText()).as(lang).isEqualTo("Take the ICE 578 at 14:05");
                List<ChatMessage> back = new ArrayList<>();
                until = System.nanoTime() + Duration.ofSeconds(60).toNanos();
                while (System.nanoTime() < until) {
                    back = store.getMessages(session);
                    if (back.size() >= 4) {
                        break;
                    }
                    Thread.sleep(300);
                }
                assertThat(back).as("Java reads the " + lang + " peer's turn").hasSize(4);
                assertThat(((UserMessage) back.get(2)).singleText()).isEqualTo("and after?");
                AiMessage answered = (AiMessage) back.get(3);
                assertThat(answered.attributes()).as(lang).containsEntry(SIGNATURE, "sig-PX1");
                assertThat(store.events(session)).extracting(e -> e.seq()).containsExactly(1L, 2L, 3L, 4L);

                // (4) Java calls the peer's model and gets the peer's reasoning with its payload
                ChatResponse served = fleet.chatModel().chat(ChatRequest.builder().messages(UserMessage.from("hello"))
                        .modelName(lang + "-thinker").build());
                assertThat(served.aiMessage().text()).as(lang).isEqualTo(lang + " answers: hello");
                assertThat(served.aiMessage().thinking()).as(lang).isEqualTo(lang + " weighed it");
                assertThat(served.aiMessage().attributes()).as(lang)
                        .containsEntry(ai.badmonkey.agentspaces.langchain4j.model.WireMapping.PAYLOAD_PREFIX + lang + ".signature", "sig-" + lang);
            }
        }
    }
}
