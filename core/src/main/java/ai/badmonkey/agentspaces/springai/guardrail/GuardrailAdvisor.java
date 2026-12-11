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

package ai.badmonkey.agentspaces.springai.guardrail;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

import java.util.Objects;

/**
 * Guardrails for a {@code ChatClient} (srad/springai-callback-updates.md SCU-S-02): the request's user messages (and
 * tool results) are screened before the call; a call's reply after it, when replies are screened. A stream's request is
 * screened; its reply is not, since chunks already sent cannot be taken back. It runs early, so it sees the user's own
 * words before memory advisors add the conversation.
 *
 * <p><b>Limits.</b> The advisor wraps the whole call. When the chat model runs the tool loop itself (Spring AI's
 * internal tool execution), the tool results it reads back never pass through here; screen them with Spring AI
 * Agent's {@code FleetGuardrailFeature}, which sees every model call. A stream's reply is not screened.
 */
public final class GuardrailAdvisor implements CallAdvisor, StreamAdvisor {

    /** Early: before memory and session advisors add history to the prompt. */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    private final FleetGuardrails guardrails;
    private final boolean toolResults;
    private final boolean replies;

    /**
     * @param guardrails  the screener
     * @param toolResults whether tool results in the prompt are screened
     * @param replies     whether a call's reply is screened
     */
    public GuardrailAdvisor(FleetGuardrails guardrails, boolean toolResults, boolean replies) {
        this.guardrails = Objects.requireNonNull(guardrails, "guardrails");
        this.toolResults = toolResults;
        this.replies = replies;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        ChatClientResponse response = chain.nextCall(screened(request));
        if (!replies || response == null || response.chatResponse() == null) {
            return response;
        }
        var reply = guardrails.screen(response.chatResponse());
        return reply == response.chatResponse() ? response : response.mutate().chatResponse(reply).build();
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(() -> chain.nextStream(screened(request)));
    }

    private ChatClientRequest screened(ChatClientRequest request) {
        var prompt = guardrails.screen(request.prompt(), toolResults);
        return prompt == request.prompt() ? request : request.mutate().prompt(prompt).build();
    }

    @Override
    public String getName() {
        return "agentspaces-guardrail";
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
