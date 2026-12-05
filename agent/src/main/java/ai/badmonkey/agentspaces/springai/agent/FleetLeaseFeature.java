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
import org.springframework.ai.agent.AttributeKey;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.Feature;
import org.springframework.ai.agent.RunHook;
import org.springframework.ai.agent.chatclient.TurnHook;
import org.springframework.ai.agent.graph.NodeInterceptor;
import org.springframework.ai.agent.model.ModelCallInterceptor;
import org.springframework.ai.agent.tools.ToolCallInterceptor;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.graph.Node;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps a served run's take alive while the run makes progress (srad/agentspaces-springai-agent.md SAA-S-02), as
 * {@code TakeLeaseAdvisor} does for a {@code ChatClient} worker: it renews the take on every model call, tool call,
 * graph node and turn, and every third of the lease while a model or tool call is in flight. A run that hangs stops
 * renewing, so its entry reappears one lease later for another replica.
 *
 * <p>The take is captured at {@code onRunStart}, on the take loop's thread where the binder bound it, into a run
 * attribute, and read from there; so parallel branches and streamed calls, which do not inherit the thread's
 * {@code TakeContext}, renew too. With no take in flight it does nothing. <b>Experimental</b>.
 */
public final class FleetLeaseFeature implements Feature, RunHook, TurnHook {

    /** The run attribute holding the take, set at the start of a served run. */
    public static final AttributeKey<TakeContext> TAKE = AttributeKey.of(FleetLeaseFeature.class.getName() + ".take",
            TakeContext.class);

    private static final System.Logger LOG = System.getLogger(FleetLeaseFeature.class.getName());

    final AtomicInteger renewals = new AtomicInteger(); // read by tests

    @Override
    public void install(ExecutionPipeline.Builder pipeline) {
        pipeline.installHook(this);
        // One interceptor type per object: SAA's AgentInterceptor is generic in its joinpoint.
        pipeline.installInterceptor((ModelCallInterceptor) this::aroundModelCall);
        pipeline.installInterceptor((ToolCallInterceptor) this::aroundToolCall);
        pipeline.installInterceptor((NodeInterceptor) this::aroundNode);
    }

    @Override
    public void onRunStart(ExecutionContext context) {
        TakeContext.current().ifPresent(take -> context.setAttribute(TAKE, take));
    }

    @Override
    public void onTurnProgress(String step, ExecutionContext context) {
        renew(context);
    }

    ChatResponse aroundModelCall(ModelCallInterceptor.Joinpoint jp, Prompt prompt, ExecutionContext context) {
        try (Keepalive ignored = keepalive(context)) {
            return jp.proceed(prompt, context);
        }
    }

    String aroundToolCall(ToolCallInterceptor.Joinpoint jp, String name, String arguments,
                                 ExecutionContext context) {
        try (Keepalive ignored = keepalive(context)) {
            return jp.proceed(name, arguments, context);
        }
    }

    Object aroundNode(NodeInterceptor.Joinpoint jp, Node<Object, Object> node, Object input,
                             ExecutionContext context) {
        renew(context);
        return jp.proceed(node, input, context);
    }

    private Keepalive keepalive(ExecutionContext context) {
        return keepalive(context.getAttribute(TAKE), renewals);
    }

    /**
     * Renews a run's take now, then every third of its lease until closed; nothing without a take (a run that is not
     * served). Also used by a {@link FleetAgent} while it waits for the fleet inside a served run.
     */
    static Keepalive keepalive(TakeContext take, AtomicInteger counter) {
        if (take == null) {
            return () -> { };
        }
        renew(take, counter);
        Duration every = take.lease().dividedBy(3);
        Thread ticker = Thread.ofVirtual().name("fleet-lease-" + take.spaceName()).start(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(every);
                    renew(take, counter);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return ticker::interrupt;
    }

    private void renew(ExecutionContext context) {
        TakeContext take = context.getAttribute(TAKE);
        if (take != null) {
            renew(take, renewals);
        }
    }

    private static void renew(TakeContext take, AtomicInteger counter) {
        try {
            take.renew();
            if (counter != null) {
                counter.incrementAndGet();
            }
        } catch (RuntimeException e) {
            // The lease already lapsed or the binding closed: another replica owns the entry now.
            LOG.log(System.Logger.Level.DEBUG, "take renewal failed in " + take.spaceName(), e);
        }
    }

    @FunctionalInterface
    interface Keepalive extends AutoCloseable {
        @Override
        void close();
    }
}
