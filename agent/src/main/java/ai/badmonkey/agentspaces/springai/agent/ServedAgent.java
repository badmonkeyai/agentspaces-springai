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

import org.springframework.ai.agent.AbstractAgent;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionContextPropagation;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.ResumeState;
import org.springframework.core.ParameterizedTypeReference;

import java.util.Map;
import java.util.Objects;

/**
 * The agent a replica actually runs for a served agent: an outer agent carrying the fleet's features, which runs the
 * user's agent nested with {@code DELEGATED} propagation. Spring AI Agent fixes an agent's features when its builder
 * builds it and applies a top-level agent's features to its subagents, so wrapping is how a built agent gains the
 * lease, checkpoint and observation features (the pattern of SAA's own {@code ConvertingAgent}).
 */
final class ServedAgent<I, O> extends AbstractAgent<I, O> {

    private final Agent<I, O> inner;

    ServedAgent(Agent<I, O> inner, String name, ExecutionPipeline pipeline) {
        super(name, inner.getDescription(), inner.getInputType(), inner.getOutputType(), Map.of(), pipeline);
        this.inner = Objects.requireNonNull(inner, "inner");
    }

    @Override
    protected O execute(I input, ExecutionContext context) {
        return inner.nestedResult(input, context, Objects.requireNonNull(getName()),
                ExecutionContextPropagation.DELEGATED).output();
    }

    /**
     * Resumes the user's agent where a checkpoint left it, on this replica or another (SAA-K-05): restores this level's
     * state, which hands the child state to the nested context, and passes on the resume value, an interrupt's answer
     * from phase 6 or none after a crash.
     */
    @Override
    protected O resume(ExecutionContext context) {
        context.restoreResumeState(ResumeState.class);
        Object value = context.consumeResumeValue(ParameterizedTypeReference.forType(Object.class));
        return inner.resumeNestedResult(context, Objects.requireNonNull(getName()), ExecutionContextPropagation.DELEGATED,
                value).output();
    }
}
