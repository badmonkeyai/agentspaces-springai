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
package ai.badmonkey.agentspaces.springai.memory;

import ai.badmonkey.agentspaces.langchain4j.memory.SpaceSessionStore;
import ai.badmonkey.agentspaces.springai.support.ScriptedChatModel;
import ai.badmonkey.agentspaces.springai.support.TestPeer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.MemoryAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.tool.function.FunctionToolCallback;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One conversation, two runtimes, two peers over TCP (srad/agentspaces-springai-agent.md SAA-M-09): a Spring AI
 * worker starts it with a tool round and a reasoning model, a LangChain4j worker on another peer resumes it from the
 * same session log, and the Spring worker resumes it again with what LangChain4j added. LangChain4j reads the flat
 * view of a message with parts (its parts mapping is W2's §10.3, still to come).
 */
class SessionInteropTest {

    private static final String FOUNDING = "springai-session-interop-v1";

    record Order(String id) {
    }

    static TestPeer springPeer;
    static TestPeer langchainPeer;

    @BeforeAll
    static void start() throws Exception {
        int seed = TestPeer.freePort();
        springPeer = TestPeer.start(FOUNDING, "test-fleet", seed, 0, "conversations");
        langchainPeer = TestPeer.start(FOUNDING, "test-fleet", TestPeer.freePort(), seed, "conversations");
        Thread.sleep(1500); // membership settles
    }

    @AfterAll
    static void stop() {
        langchainPeer.close();
        springPeer.close();
    }

    @Test
    @Timeout(120)
    void aSpringWorkerAndALangChain4jWorkerCarryOneConversation() throws Exception {
        SpaceSessionRepository repository = new SpaceSessionRepository(springPeer.spaces.get("conversations"),
                Duration.ofHours(1));
        SessionService sessions = DefaultSessionService.builder().sessionRepository(repository)
                .defaultTimeToLive(Duration.ofHours(1)).build();
        AtomicInteger pricings = new AtomicInteger();
        ScriptedChatModel model = new ScriptedChatModel(prompt -> {
            Message last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            if (last instanceof ToolResponseMessage tool) {
                return AssistantMessage.builder()
                        .reasoning(new ReasoningPart("sum the lines", null,
                                new OpaquePayload("anthropic", "signature", "sig-1"), Map.of()))
                        .content("order 1 is " + tool.getResponses().get(0).responseData()).build();
            }
            if (last.getText().equals("price order 1")) {
                return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                        "c1", "function", "pricer", "{\"id\":\"1\"}"))).build();
            }
            return new AssistantMessage("you're welcome");
        });
        ChatClient spring = ChatClient.builder(model)
                .defaultAdvisors(new FleetSessionAdvisors(sessions, Optional::empty, b -> { }).advisors())
                .defaultTools(FunctionToolCallback.builder("pricer", (Order o) -> {
                    pricings.incrementAndGet();
                    return "28.50";
                }).description("prices an order").inputType(Order.class).build())
                .build();

        // Spring starts the conversation, with a tool round.
        spring.prompt().user("price order 1").advisors(a -> a.param(MemoryAdvisor.CONVERSATION_ID, "trip-7"))
                .call().content();
        assertThat(repository.findEvents("trip-7", EventFilter.all())).hasSize(4);

        // LangChain4j, on the other peer, resumes it from the same log.
        SpaceSessionStore store = new SpaceSessionStore(langchainPeer.spaces.get("conversations"), Duration.ofHours(1),
                0, "langchain4j-worker");
        await(() -> store.getMessages("trip-7").size() == 4, Duration.ofSeconds(30));
        ChatMemory memory = MessageWindowChatMemory.builder().id("trip-7").maxMessages(20).chatMemoryStore(store)
                .build();
        List<ChatMessage> resumed = memory.messages();
        assertThat(resumed.get(1)).isInstanceOfSatisfying(AiMessage.class,
                ai -> assertThat(ai.toolExecutionRequests()).singleElement()
                        .satisfies(r -> assertThat(r.name()).isEqualTo("pricer")));
        assertThat(resumed.get(2)).isInstanceOfSatisfying(ToolExecutionResultMessage.class,
                t -> assertThat(t.text()).isEqualTo("28.50"));
        assertThat(resumed.get(3)).isInstanceOfSatisfying(AiMessage.class,
                ai -> assertThat(ai.text()).isEqualTo("order 1 is 28.50"));
        memory.add(dev.langchain4j.data.message.UserMessage.from("and order 2?"));
        memory.add(AiMessage.from("order 2 is 31.00"));

        // Spring resumes it with what LangChain4j added; the tool does not run again.
        await(() -> repository.findEvents("trip-7", EventFilter.all()).size() == 6, Duration.ofSeconds(30));
        spring.prompt().user("thanks").advisors(a -> a.param(MemoryAdvisor.CONVERSATION_ID, "trip-7"))
                .call().content();
        List<String> lastPrompt = model.prompts.get(model.prompts.size() - 1).getInstructions().stream()
                .map(Message::getText).toList();
        assertThat(lastPrompt).containsSubsequence("price order 1", "order 1 is 28.50", "and order 2?",
                "order 2 is 31.00", "thanks");
        assertThat(pricings).hasValue(1);
        AssistantMessage withReasoning = (AssistantMessage) repository.findEvents("trip-7", EventFilter.all())
                .get(3).getMessage();
        assertThat(withReasoning.getReasoning()).as("LangChain4j's writes left Spring's parts intact")
                .singleElement().satisfies(r -> assertThat(r.payload().data()).isEqualTo("sig-1"));
    }

    private static void await(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(50);
        }
    }
}
