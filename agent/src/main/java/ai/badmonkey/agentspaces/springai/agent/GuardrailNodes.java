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

import ai.badmonkey.agentspaces.guardrail.GuardrailPolicy;
import ai.badmonkey.agentspaces.guardrail.Guardrails;
import ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails;
import org.springframework.ai.graph.Node;

import java.util.Objects;
import java.util.function.Function;

/**
 * Graph nodes that screen text with the fleet's guardrails (srad/springai-callback-updates.md SCU-S-03). A screen node
 * returns {@link Screened} instead of throwing, so a graph routes a refused input to a polite reply with a pure edge and
 * spends no model call on it.
 */
public final class GuardrailNodes {

    private GuardrailNodes() {
    }

    /**
     * A node that screens {@code textOf(input)} as a user's prompt.
     *
     * @param name       the node's name
     * @param inputType  the node's input type
     * @param guardrails the screener
     * @param textOf     the text to screen
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <I> Node<I, Screened<I>> screen(String name, Class<I> inputType, FleetGuardrails guardrails,
                                                  Function<I, String> textOf) {
        Objects.requireNonNull(guardrails, "guardrails");
        Objects.requireNonNull(textOf, "textOf");
        Class<Screened<I>> out = (Class<Screened<I>>) (Class) Screened.class;
        return Node.builder(name).inputType(inputType).outputType(out).action(input -> {
            String text = textOf.apply(input);
            Guardrails.Outcome o = guardrails.screen(FleetGuardrails.PROMPT, text);
            if (o.stopped()) {
                return new Screened<>(input, false, "", o.stoppedBy(), o.stopAction());
            }
            boolean redacted = !Objects.equals(o.content(), text == null ? "" : text);
            return new Screened<>(input, true, o.content(), "", redacted ? GuardrailPolicy.REDACT : GuardrailPolicy.PASS);
        }).build();
    }
}
