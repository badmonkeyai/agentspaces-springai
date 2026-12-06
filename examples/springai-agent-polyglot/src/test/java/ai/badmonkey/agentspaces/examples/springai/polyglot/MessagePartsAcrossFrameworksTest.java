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

import ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet;
import ai.badmonkey.agentspaces.langchain4j.LangChain4jFleet;
import ai.badmonkey.agentspaces.langchain4j.LangChain4jSettings;
import ai.badmonkey.agentspaces.langchain4j.memory.SpaceSessionStore;
import ai.badmonkey.agentspaces.runtime.FleetRuntime;
import ai.badmonkey.agentspaces.runtime.PropertiesLoader;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import ai.badmonkey.agentspaces.springai.agent.AgentServing;
import ai.badmonkey.agentspaces.springai.agent.FleetAgentServer;
import ai.badmonkey.agentspaces.springai.agent.FleetAgents;
import com.embabel.agent.api.annotation.AchievesGoal;
import com.embabel.agent.api.annotation.Action;
import com.embabel.agent.api.common.OperationContext;
import com.embabel.agent.api.invocation.AgentInvocation;
import com.embabel.agent.core.AgentPlatform;
import com.embabel.agent.spi.support.springai.SpringAiLlmService;
import com.embabel.common.core.thinking.ThinkingResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.agent.AbstractAgent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionContextPropagation;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.chatclient.ChatClientAgent;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.session.SessionService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.util.MimeTypeUtils;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Message parts across the Spring family of frameworks (srad/agentspaces-springai-agent.md §10.13): a reasoning part
 * with its provider signature, and a tool result marked as an error that carries media, travel between Spring AI,
 * Spring AI Agent and Embabel through the fleet model service and the session log, each framework in its own role:
 *
 * <ol>
 *   <li>a model server peer answers through the fleet model with reasoning and a signature;</li>
 *   <li>Spring AI, on its own peer, asks through {@code ChatClient} with session memory, gets the reasoning back
 *       whole, and adds a failed tool result with a chart to the conversation;</li>
 *   <li>a Spring AI Agent served agent, on another peer, continues the conversation from the session log, and the
 *       model server receives the reasoning (signature intact) and the tool error (flag and media intact);</li>
 *   <li>an Embabel agent, in the same process as the Spring AI Agent, asks the fleet model with its thinking API
 *       (Embabel 1.5.2 reads thinking from text, so the reasoning part stops at its {@code ChatModel}).</li>
 * </ol>
 */
class MessagePartsAcrossFrameworksTest {

    private static final String SESSION = "trip-PX1";
    private static final OpaquePayload SIGNATURE = new OpaquePayload("anthropic", "signature", "sig-PX1");

    /** A question for the served agent, and its answer. */
    public record Ask(String text) {
    }

    public record Reply(String text) {
    }

    /** A question for the Embabel agent, and its advice. */
    public record TripQuestion(String text) {
    }

    public record Advice(String text, List<String> thinking) {
    }

    /** The model behind the model server: it records every prompt and answers with reasoning and a signature. */
    static final class Thinker implements ChatModel {
        final List<Prompt> prompts = new CopyOnWriteArrayList<>();

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            AssistantMessage answer = AssistantMessage.builder()
                    .reasoning(new ReasoningPart("weighing rail against coach", "rail is faster", SIGNATURE,
                            Map.of("provider", "anthropic")))
                    .content("Take the ICE 578 at 14:05").build();
            return new ChatResponse(List.of(new Generation(answer)));
        }
    }

    /** The model server peer. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    public static class ThinkerApp {
        @Bean
        Thinker thinker() {
            return new Thinker();
        }

        @Bean
        SpringAiLlmService scriptedLlm(Thinker thinker) {
            return new SpringAiLlmService("scripted", "test", thinker);
        }
    }

    /** A peer of the frameworks: the fleet model for Spring AI, the served agent's model and Embabel's model. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    public static class FrameworksApp {
        /** Embabel's model: the fleet's, under the model name the model server serves. */
        @Bean
        SpringAiLlmService fleetLlm(@Qualifier("fleetChatModel") ChatModel fleet) {
            return new SpringAiLlmService("thinker", "fleet", fleet);
        }

        @Bean
        TripAdvisor tripAdvisor() {
            return new TripAdvisor();
        }
    }

    /** The Embabel agent: it asks the fleet model with Embabel's thinking API. */
    @com.embabel.agent.api.annotation.Agent(name = "trip-advisor", description = "Advises on a disrupted trip")
    public static class TripAdvisor {
        @Action(description = "Asks the fleet model, thinking")
        @AchievesGoal(description = "advice on a trip")
        public Advice advise(TripQuestion question, OperationContext context) {
            ThinkingResponse<String> answer = context.ai().withLlm("thinker").thinking()
                    .generateText(question.text());
            return new Advice(answer.getResult(), answer.getThinkingBlocks().stream()
                    .map(Object::toString).toList());
        }
    }

    /** The served agent: one chat turn on the run's conversation, through the fleet model. */
    static final class Concierge extends AbstractAgent<Ask, Reply> {
        private final ChatClientAgent<String, String> chat;

        Concierge(ChatModel model) {
            super("concierge", "Answers travelers", ParameterizedTypeReference.forType(Ask.class),
                    ParameterizedTypeReference.forType(Reply.class), Map.of(), ExecutionPipeline.builder().build());
            this.chat = ChatClientAgent.of(ChatClient.create(model));
        }

        @Override
        protected Reply execute(Ask input, ExecutionContext context) {
            return new Reply(chat.nestedResult(input.text(), context, "chat", ExecutionContextPropagation.DELEGATED)
                    .output());
        }
    }

    private static final String SIGNATURE_KEY =
            ai.badmonkey.agentspaces.langchain4j.model.WireMapping.PAYLOAD_PREFIX + "anthropic.signature";

    /** A LangChain4j peer's runtime properties, in the same group. */
    private static Map<String, Object> langchain4j(int port, int seed) {
        Map<String, Object> properties = new java.util.HashMap<>();
        properties.put("agentspaces.security.profile", "dev-local");
        properties.put("agentspaces.bind", "127.0.0.1:" + port);
        properties.put("agentspaces.groups[0].name", "springai-agent-desk");
        properties.put("agentspaces.groups[0].founding", DeskFleet.FOUNDING);
        properties.put("agentspaces.groups[0].seeds[0]", "127.0.0.1:" + seed);
        properties.put("agentspaces.groups[0].spaces[0].name", "desk");
        properties.put("agentspaces.groups[0].spaces[1].name", "checkpoints");
        properties.put("agentspaces.groups[0].spaces[2].name", "model-requests");
        properties.put("agentspaces.groups[0].spaces[3].name", "conversations");
        return properties;
    }

    private static Map<String, Object> properties(int port, int seed) {
        Map<String, Object> properties = DeskFleet.node(port, seed);
        properties.put("agentspaces.groups[0].spaces[2].name", "model-requests");
        properties.put("agentspaces.groups[0].spaces[3].name", "conversations");
        return properties;
    }

    private static Map<String, Object> modelServer(int port) {
        Map<String, Object> properties = properties(port, 0);
        properties.put("agentspaces.springai.model-server.enabled", "true");
        properties.put("agentspaces.springai.model-server.models[0]", "thinker");
        return properties;
    }

    private static Map<String, Object> frameworks(int port, int seed) {
        Map<String, Object> properties = properties(port, seed);
        properties.put("agentspaces.springai.model-client.enabled", "true");
        properties.put("agentspaces.springai.model-client.model", "thinker");
        properties.put("agentspaces.springai.memory.enabled", "true");
        return properties;
    }

    private static ConfigurableApplicationContext start(Class<?> app, Map<String, Object> properties) {
        // Embabel names the model it asks for by its LLM's name: on the frameworks' peers that is the fleet's model.
        String llm = app == ThinkerApp.class ? "scripted" : "thinker";
        return new SpringApplicationBuilder(app).properties(properties).run("--embabel.models.default-llm=" + llm);
    }

    @Test
    @Timeout(240)
    void reasoningAndAToolErrorTravelBetweenSpringAiSpringAiAgentAndEmbabel() throws Exception {
        int seed = freePort();
        try (ConfigurableApplicationContext models = start(ThinkerApp.class, modelServer(seed));
             ConfigurableApplicationContext springAi = start(FrameworksApp.class, frameworks(freePort(), seed));
             ConfigurableApplicationContext agents = start(FrameworksApp.class, frameworks(freePort(), seed))) {
            Thinker thinker = models.getBean(Thinker.class);

            // 1-2. Spring AI asks the fleet model with session memory; the reasoning comes back whole.
            ChatClient chat = springAi.getBean(ChatClient.Builder.class).build();
            ChatResponse first = chat.prompt().user("Which way to Munich?")
                    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, SESSION)).call().chatResponse();
            AssistantMessage answered = first.getResult().getOutput();
            assertThat(answered.getText()).isEqualTo("Take the ICE 578 at 14:05");
            assertThat(answered.getReasoning()).singleElement().satisfies(r -> {
                assertThat(r.text()).isEqualTo("weighing rail against coach");
                assertThat(r.payload()).isEqualTo(SIGNATURE);
            });

            // Spring AI adds a failed tool call with a chart to the conversation.
            Media chart = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new byte[] {7, 3, 1}).name("chart")
                    .build();
            SessionService sessionsA = springAi.getBean(SessionService.class);
            sessionsA.appendMessage(SESSION, ToolResponseMessage.builder()
                    .result(new ToolResultPart("c1", "fares", List.of(TextPart.of("the fare service timed out"),
                            MediaPart.of(chart)), true, null, Map.of())).build());

            // The conversation, parts and all, is in the session log for every peer.
            SessionService sessionsB = agents.getBean(SessionService.class);
            await(() -> sessionsB.getMessages(SESSION).size() >= 3, Duration.ofSeconds(30));
            List<Message> logged = sessionsB.getMessages(SESSION);
            assertThat(logged).filteredOn(AssistantMessage.class::isInstance).singleElement()
                    .satisfies(m -> assertThat(((AssistantMessage) m).getReasoning().get(0).payload())
                            .isEqualTo(SIGNATURE));

            // 3. A Spring AI Agent served agent continues the conversation on another peer, through the fleet model.
            ChatModel fleetModel = agents.getBean("fleetChatModel", ChatModel.class);
            try (AutoCloseable serving = agents.getBean(FleetAgentServer.class).serve(new Concierge(fleetModel),
                    AgentServing.of("concierge", Ask.class, Reply.class).withSpace("desk")
                            .withLease(Duration.ofSeconds(30)))) {
                FleetAgents callers = springAi.getBean(FleetAgents.class);
                await(() -> !callers.producing(Reply.class).isEmpty(), Duration.ofSeconds(60));
                int before = thinker.prompts.size();
                Reply reply = callers.agent("concierge", Ask.class, Reply.class).inSession(SESSION)
                        .result(new Ask("And if the fare service is down?")).output();
                assertThat(reply.text()).isEqualTo("Take the ICE 578 at 14:05");

                // The model server received the earlier reasoning, signature intact, and the tool error with its chart.
                Prompt received = thinker.prompts.get(thinker.prompts.size() - 1);
                assertThat(thinker.prompts.size()).isGreaterThan(before);
                assertThat(received.getInstructions()).filteredOn(AssistantMessage.class::isInstance)
                        .anySatisfy(m -> {
                            ReasoningPart reasoning = ((AssistantMessage) m).getReasoning().get(0);
                            assertThat(reasoning.payload()).isEqualTo(SIGNATURE);
                            assertThat(reasoning.replayableTo("anthropic")).isTrue();
                        });
                assertThat(received.getInstructions()).filteredOn(ToolResponseMessage.class::isInstance)
                        .anySatisfy(m -> {
                            ToolResultPart result = ((ToolResponseMessage) m).getResults().get(0);
                            assertThat(result.isError()).isTrue();
                            assertThat(((MediaPart) result.content().get(1)).media().getDataAsByteArray())
                                    .containsExactly(7, 3, 1);
                        });
            }

            // 4. LangChain4j, on its own peer, reads the conversation from the session log and continues it through the
            //    fleet model: the reasoning it cannot represent rides in its attributes and reaches the model whole.
            try (FleetRuntime langchain = FleetRuntime.start(PropertiesLoader.flat(langchain4j(freePort(), seed)))) {
                SpaceSessionStore store = new SpaceSessionStore(langchain.context().group().space("conversations"),
                        Duration.ofHours(1), 0, "langchain4j");
                await(() -> store.getMessages(SESSION).size() >= 5, Duration.ofSeconds(30));
                List<ChatMessage> history = new java.util.ArrayList<>(store.getMessages(SESSION));
                dev.langchain4j.data.message.AiMessage spring = history.stream()
                        .filter(dev.langchain4j.data.message.AiMessage.class::isInstance)
                        .map(dev.langchain4j.data.message.AiMessage.class::cast).findFirst().orElseThrow();
                assertThat(spring.thinking()).isEqualTo("weighing rail against coach");
                assertThat(spring.attributes()).containsEntry(SIGNATURE_KEY, "sig-PX1");
                assertThat(history).filteredOn(ToolExecutionResultMessage.class::isInstance).anySatisfy(m ->
                        assertThat(((ToolExecutionResultMessage) m).isError()).isTrue());

                LangChain4jFleet fleet = LangChain4jFleet.builder(langchain)
                        .modelClient(LangChain4jSettings.ModelClient.of("thinker")).build();
                history.add(dev.langchain4j.data.message.UserMessage.from("One more question"));
                int before = thinker.prompts.size();
                dev.langchain4j.model.chat.response.ChatResponse answer = fleet.chatModel().chat(
                        dev.langchain4j.model.chat.request.ChatRequest.builder().messages(history).build());
                assertThat(answer.aiMessage().thinking()).isEqualTo("weighing rail against coach");
                assertThat(answer.aiMessage().attributes()).containsEntry(SIGNATURE_KEY, "sig-PX1");

                // The Spring model server received the earlier reasoning from LangChain4j, signature intact.
                assertThat(thinker.prompts.size()).isGreaterThan(before);
                Prompt viaLangChain4j = thinker.prompts.get(thinker.prompts.size() - 1);
                assertThat(viaLangChain4j.getInstructions()).filteredOn(AssistantMessage.class::isInstance)
                        .anySatisfy(m -> assertThat(((AssistantMessage) m).getReasoning().get(0).payload())
                                .isEqualTo(SIGNATURE));
                assertThat(viaLangChain4j.getInstructions()).filteredOn(ToolResponseMessage.class::isInstance)
                        .anySatisfy(m -> assertThat(((ToolResponseMessage) m).getResults().get(0).isError())
                                .isTrue());

                // 4b. Groovy, with no model framework (§10.15), reads the same conversation from the session log and
                //     continues it through the Spring model server: the reasoning and the tool error go back whole.
                ai.badmonkey.agentspaces.groovy.models.Session groovy =
                        ai.badmonkey.agentspaces.groovy.models.Sessions.over(langchain).session(SESSION);
                assertThat(groovy.getMessages()).filteredOn(m -> "assistant".equals(m.role()))
                        .flatMap(m -> m.parts()).filteredOn(p -> p.payload() != null)
                        .anySatisfy(p -> assertThat(p.payload().data()).isEqualTo("sig-PX1"));
                groovy.leftShift("And from Groovy?");
                int beforeGroovy = thinker.prompts.size();
                ai.badmonkey.agentspaces.groovy.models.Reply reply = groovy.chat(
                        ai.badmonkey.agentspaces.groovy.models.Models.over(java.util.Map.of("model", "thinker"), langchain));
                assertThat(reply.getThinking()).isEqualTo("weighing rail against coach");
                assertThat(reply.getReasoning().get(0).payload().data()).isEqualTo("sig-PX1");
                assertThat(thinker.prompts.size()).isGreaterThan(beforeGroovy);
                Prompt viaGroovy = thinker.prompts.get(thinker.prompts.size() - 1);
                assertThat(viaGroovy.getInstructions()).filteredOn(AssistantMessage.class::isInstance)
                        .anySatisfy(m -> assertThat(((AssistantMessage) m).getReasoning().get(0).payload())
                                .isEqualTo(SIGNATURE));
                assertThat(viaGroovy.getInstructions()).filteredOn(ToolResponseMessage.class::isInstance)
                        .anySatisfy(m -> assertThat(((ToolResponseMessage) m).getResults().get(0).isError())
                                .isTrue());
                assertThat(groovy.getMessages().get(groovy.getMessages().size() - 1).role()).isEqualTo("assistant");
            }

            // 5. Embabel, in the same process as the Spring AI Agent, asks the fleet model with its thinking API.
            int before = thinker.prompts.size();
            Advice advice = AgentInvocation.create(agents.getBean(AgentPlatform.class), Advice.class)
                    .invoke(new TripQuestion("Is the coach worth it?"));
            assertThat(thinker.prompts.size()).as("Embabel's call went through the fleet model").isGreaterThan(before);
            assertThat(advice.text()).contains("Take the ICE 578");
            // Embabel 1.5.2's thinking API reads think blocks from the reply's text, not Spring AI 2.1's reasoning
            // parts, so the reasoning the fleet delivers to its ChatModel does not reach advice.thinking() (§10.13).
        }
    }

    private static void await(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(100);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
