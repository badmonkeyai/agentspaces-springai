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

import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.Feature;
import org.springframework.ai.agent.tools.ToolCallInterceptor;

/**
 * A fleet tool the rule gate refused answers the model with the refusal (srad/springai-callback-updates.md §10.12): the
 * worker's binder wrote {@code Refused}, the fleet call threw {@link FleetRefusedException}, and the model reads
 * {@code {"refused":true,"kind":...}} as the tool's result, as it would from {@link FleetRulesFeature}'s dry check. Every
 * served agent has it.
 */
public final class FleetRefusalFeature implements Feature, ToolCallInterceptor {

    @Override
    public void install(ExecutionPipeline.Builder pipeline) {
        pipeline.installInterceptor(this);
    }

    @Override
    public String aroundToolCall(Joinpoint joinpoint, String name, String arguments, ExecutionContext context) {
        try {
            return joinpoint.proceed(name, arguments, context);
        } catch (RuntimeException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof FleetRefusedException refused) {
                    return refused.toolResult();
                }
            }
            throw e;
        }
    }
}
