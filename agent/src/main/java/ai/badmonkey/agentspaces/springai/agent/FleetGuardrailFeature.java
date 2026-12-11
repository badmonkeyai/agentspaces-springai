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

import ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.Feature;
import org.springframework.ai.agent.model.ModelCallInterceptor;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.Objects;

/**
 * Guardrails on every model call of a Spring AI Agent run (srad/springai-callback-updates.md SCU-S-01): the prompt's
 * user messages and, with {@code toolResults}, the tool results read back to the model are screened before the call
 * (an injection can arrive in an order's notes as well as from the user), and with {@code replies} the reply after it.
 * A stop throws {@code GuardrailRefusedException}, which ends the node; a redaction rewrites the text. A feature on a
 * served agent covers its subgraphs and subagents too.
 */
public final class FleetGuardrailFeature implements Feature, ModelCallInterceptor {

    private final FleetGuardrails guardrails;
    private final boolean toolResults;
    private final boolean replies;

    public FleetGuardrailFeature(FleetGuardrails guardrails, boolean toolResults, boolean replies) {
        this.guardrails = Objects.requireNonNull(guardrails, "guardrails");
        this.toolResults = toolResults;
        this.replies = replies;
    }

    @Override
    public void install(ExecutionPipeline.Builder pipeline) {
        pipeline.installInterceptor(this);
    }

    @Override
    public ChatResponse aroundModelCall(Joinpoint joinpoint, Prompt prompt, ExecutionContext context) {
        ChatResponse response = joinpoint.proceed(guardrails.screen(prompt, toolResults), context);
        return replies ? guardrails.screen(response) : response;
    }
}
