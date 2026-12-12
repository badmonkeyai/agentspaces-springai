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

import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.api.observation.AgentSpacesInstrumentation;
import org.springframework.ai.agent.AttributeKey;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.Feature;
import org.springframework.ai.agent.RunHook;
import org.springframework.ai.agent.graph.NodeInterceptor;
import org.springframework.ai.agent.model.ModelCallInterceptor;
import org.springframework.ai.agent.tools.ToolCallInterceptor;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.graph.Node;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * A served run's steps as AgentSpaces observations (srad/agentspaces-springai-agent.md SAA-O-01, O-02): each graph
 * node, model call and tool call is an {@link AgentStepContext} observation through the binder's
 * {@link AgentSpacesInstrumentation} (AS-128), nested under the take's process observation, so a trace shows the run
 * inside the take on every replica that ran it.
 *
 * <p>Steps on the take's thread nest directly, the process observation being in scope there. Steps on other threads
 * (parallel branches, streamed model calls) run inside the run's scope, captured with
 * {@link AgentSpacesInstrumentation#wrap} when the run starts; a step nested in such a step nests under it. Model
 * calls on those threads also run with the take bound, so fleet usage (F6) attributes them to the served agent and
 * its run. With the no-op instrumentation the steps run as they would without this feature.
 */
public final class FleetObservationFeature implements Feature, RunHook {

    private static final AttributeKey<Scope> SCOPE = AttributeKey.of(FleetObservationFeature.class.getName() + ".scope",
            Scope.class);
    private static final ThreadLocal<Supplier<Object>> PENDING = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_RUN_SCOPE = new ThreadLocal<>();

    private final Supplier<AgentSpacesInstrumentation> instrumentation;
    private final String serving;

    /**
     * @param instrumentation the binder's instrumentation
     * @param serving         the serving's name, a low-cardinality key
     */
    public FleetObservationFeature(AgentSpacesInstrumentation instrumentation, String serving) {
        this(constant(instrumentation), serving);
    }

    private static Supplier<AgentSpacesInstrumentation> constant(AgentSpacesInstrumentation instrumentation) {
        Objects.requireNonNull(instrumentation, "instrumentation");
        return () -> instrumentation;
    }

    /**
     * The feature over the binder's instrumentation as it is when each step runs, not when the agent was served: a
     * Spring context hands the instrumentation to the fleet at its earliest lifecycle phase, after served agents are
     * bound (srad/springai-callback-updates.md §10.15).
     *
     * @param instrumentation the binder's instrumentation, read at each step
     * @param serving         the serving's name
     */
    public FleetObservationFeature(Supplier<AgentSpacesInstrumentation> instrumentation, String serving) {
        this.instrumentation = Objects.requireNonNull(instrumentation, "instrumentation");
        this.serving = Objects.requireNonNull(serving, "serving");
    }

    @Override
    public void install(ExecutionPipeline.Builder pipeline) {
        pipeline.installHook(this);
        pipeline.installInterceptor((NodeInterceptor) this::aroundNode);
        pipeline.installInterceptor((ModelCallInterceptor) this::aroundModelCall);
        pipeline.installInterceptor((ToolCallInterceptor) this::aroundToolCall);
    }

    @Override
    public void onRunStart(ExecutionContext context) {
        // Captured on the take's thread, where its process observation is current; reused on other threads.
        context.setAttribute(SCOPE, new Scope(instrumentation.get().wrap(() -> PENDING.get().get())));
    }

    Object aroundNode(NodeInterceptor.Joinpoint jp, Node<Object, Object> node, Object input, ExecutionContext context) {
        return observe(context, "node", node.getName(), () -> jp.proceed(node, input, context));
    }

    ChatResponse aroundModelCall(ModelCallInterceptor.Joinpoint jp, Prompt prompt, ExecutionContext context) {
        String model = prompt.getOptions() != null && prompt.getOptions().getModel() != null
                ? prompt.getOptions().getModel() : "model";
        TakeContext take = context.getAttribute(FleetLeaseFeature.TAKE);
        boolean bind = take != null && TakeContext.current().isEmpty();
        if (bind) {
            TakeContext.bind(take); // so fleet usage attributes a call on another thread to this run
        }
        try {
            // the call's usage names this run on every attempt, also after a resume that holds its answer's take
            String run = context.getRunId() == null ? null : context.getRunId().runId();
            return ai.badmonkey.agentspaces.springai.usage.UsageAttribution.forRun(run,
                    () -> (ChatResponse) observe(context, "model", model, () -> jp.proceed(prompt, context)));
        } finally {
            if (bind) {
                TakeContext.unbind();
            }
        }
    }

    String aroundToolCall(ToolCallInterceptor.Joinpoint jp, String name, String arguments, ExecutionContext context) {
        return (String) observe(context, "tool", name, () -> jp.proceed(name, arguments, context));
    }

    private Object observe(ExecutionContext context, String kind, String step, Supplier<Object> work) {
        Supplier<Object> observed = () -> instrumentation.get().observe(
                () -> new AgentStepContext(serving, kind, step, context.getRunId().runId(), context.getPath()),
                c -> work.get());
        Scope scope = context.getAttribute(SCOPE);
        if (scope == null || TakeContext.current().isPresent() || Boolean.TRUE.equals(IN_RUN_SCOPE.get())) {
            return observed.get(); // the take's thread, or already inside the run's scope on this thread
        }
        PENDING.set(observed);
        IN_RUN_SCOPE.set(Boolean.TRUE);
        try {
            return scope.enter().get();
        } finally {
            IN_RUN_SCOPE.remove();
            PENDING.remove();
        }
    }

    /** The run's observation scope, re-entered on other threads. */
    private record Scope(Supplier<Object> enter) {
    }
}
