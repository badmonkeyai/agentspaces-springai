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

import ai.badmonkey.agentspaces.constraints.ConstraintGate;
import ai.badmonkey.agentspaces.constraints.Event;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionPipeline;
import org.springframework.ai.agent.Feature;
import org.springframework.ai.agent.tools.ToolCallInterceptor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The fleet's rules on a model's tool calls (srad/springai-callback-updates.md SCU-S-04): before a registered tool runs,
 * its arguments are turned into the draft of the entry the tool will write and dry-checked against the rule gate. A
 * refusal becomes the tool's result, which the model reads, as a tool error is (a JSON object naming the rule, the kind
 * and the reason), without a fleet round trip. The tool's own peer judges again for real when it writes, so this is a
 * fast answer, never the only check. A tool not registered, arguments that do not decode, or a peer with no gate:
 * the call goes on.
 */
public final class FleetRulesFeature implements Feature, ToolCallInterceptor {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private record ToolRule<A>(Class<A> argsType, Function<A, ?> draftOf, String wireType) {
    }

    private final Supplier<ConstraintGate> gate;
    private final Map<String, ToolRule<?>> tools = new ConcurrentHashMap<>();
    private final AtomicLong checked = new AtomicLong();
    private final Map<String, AtomicLong> refused = new ConcurrentHashMap<>();

    private FleetRulesFeature(Supplier<ConstraintGate> gate) {
        this.gate = Objects.requireNonNull(gate, "gate");
    }

    /** A feature over a gate, such as the group's ({@code () -> group.binder().constraintGate()}). */
    public static FleetRulesFeature over(Supplier<ConstraintGate> gate) {
        return new FleetRulesFeature(gate);
    }

    /**
     * Checks a tool's calls.
     *
     * @param toolName the tool's name as the model calls it
     * @param argsType what its arguments decode to
     * @param draftOf  the draft of the entry the tool will write, which the rules judge (its approval included)
     * @return this feature
     */
    public <A> FleetRulesFeature tool(String toolName, Class<A> argsType, Function<A, ?> draftOf) {
        return tool(toolName, argsType, draftOf, null);
    }

    /** As {@link #tool(String, Class, Function)}, judged as {@code wireType} (null for the draft's class). */
    public <A> FleetRulesFeature tool(String toolName, Class<A> argsType, Function<A, ?> draftOf, String wireType) {
        tools.put(Objects.requireNonNull(toolName, "toolName"),
                new ToolRule<>(Objects.requireNonNull(argsType, "argsType"), Objects.requireNonNull(draftOf, "draftOf"), wireType));
        return this;
    }

    @Override
    public void install(ExecutionPipeline.Builder pipeline) {
        pipeline.installInterceptor(this);
    }

    @Override
    public String aroundToolCall(Joinpoint joinpoint, String name, String arguments, ExecutionContext context) {
        ToolRule<?> rule = tools.get(name);
        ConstraintGate g = rule == null ? null : gate.get();
        if (rule == null || g == null) {
            return joinpoint.proceed(name, arguments, context);
        }
        Object draft;
        try {
            draft = draftOf(rule, arguments);
        } catch (RuntimeException | com.fasterxml.jackson.core.JacksonException e) {
            return joinpoint.proceed(name, arguments, context); // the tool says what is wrong with its arguments
        }
        checked.incrementAndGet();
        ConstraintGate.Decision d = g.check(draft, rule.wireType() == null ? draft.getClass().getName() : rule.wireType(),
                Map.of(), Event.Kind.WRITTEN);
        if (d.admitted()) {
            return joinpoint.proceed(name, arguments, context);
        }
        refused.computeIfAbsent(d.kind(), k -> new AtomicLong()).incrementAndGet();
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("refused", true);
        answer.put("rule", d.unit());
        answer.put("kind", d.kind());
        answer.put("reason", d.reason());
        if (!d.desk().isEmpty()) {
            answer.put("desk", d.desk());
        }
        try {
            return JSON.writeValueAsString(answer);
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            return "{\"refused\":true,\"kind\":\"" + d.kind() + "\"}";
        }
    }

    @SuppressWarnings("unchecked")
    private static <A> Object draftOf(ToolRule<A> rule, String arguments) throws com.fasterxml.jackson.core.JacksonException {
        A args = JSON.readValue(arguments == null || arguments.isBlank() ? "{}" : arguments, rule.argsType());
        return Objects.requireNonNull(rule.draftOf().apply(args), "draft");
    }

    /** How many tool calls were checked. */
    public long checked() {
        return checked.get();
    }

    /** Refusals by kind. */
    public Map<String, Long> refused() {
        Map<String, Long> out = new java.util.TreeMap<>();
        refused.forEach((k, v) -> out.put(k, v.get()));
        return out;
    }
}
