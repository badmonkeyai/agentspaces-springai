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

import ai.badmonkey.agentspaces.guardrail.BuiltinProvider;
import ai.badmonkey.agentspaces.guardrail.GuardrailPolicy;
import ai.badmonkey.agentspaces.guardrail.GuardrailProvider;
import ai.badmonkey.agentspaces.guardrail.Guardrails;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Guardrails for Spring AI (srad/springai-callback-updates.md SCU-S-01 to S-03): one policy of the core guardrails
 * (AS-055) applied to what reaches a model and what comes back. A user message and a tool result are screened before
 * the call, a reply after it; {@code redact} rewrites the text, {@code refuse} and {@code quarantine} throw
 * {@link GuardrailRefusedException}. The same screener serves the Spring AI Agent feature, the {@code ChatClient}
 * advisor and the screen node, so all three count alike. Counts and exceptions name checks and actions, never content.
 */
public final class FleetGuardrails {

    /** A user's message. */
    public static final String PROMPT = "prompt";
    /** A tool's result, read back to the model. */
    public static final String TOOL_RESULT = "tool-result";
    /** The model's reply. */
    public static final String REPLY = "reply";

    private final GuardrailPolicy policy;
    private final List<GuardrailProvider> providers;
    private final Duration timeout;
    private final InstantSource clock;
    private final AtomicLong screened = new AtomicLong();
    private final Map<String, AtomicLong> outcomes = new ConcurrentHashMap<>();

    /**
     * @param policy    the checks to run (their {@code where} is {@code gateway})
     * @param providers the providers; the built-in one when empty
     * @param timeout   how long one check may take before the policy's {@code onError} applies
     * @param clock     the clock for findings
     */
    public FleetGuardrails(GuardrailPolicy policy, List<GuardrailProvider> providers, Duration timeout, InstantSource clock) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.providers = providers == null || providers.isEmpty() ? List.of(new BuiltinProvider()) : List.copyOf(providers);
        this.timeout = timeout == null ? Duration.ofSeconds(2) : timeout;
        this.clock = clock == null ? InstantSource.system() : clock;
    }

    /**
     * Built-in checks from {@code kind[:action]} specs, such as {@code prompt-injection} (refuses) or
     * {@code personal-data:redact}.
     */
    public static FleetGuardrails builtin(String... checks) {
        return new FleetGuardrails(policy(List.of(checks), GuardrailPolicy.REFUSE), List.of(), null, null);
    }

    /**
     * A policy of built-in checks from {@code kind[:action[:a|b]]} specs; an action left out is {@code refuse}. The third
     * part is the check's list option, {@code |}-separated (a property list already splits on commas):
     * {@code classes} for {@code personal-data} (default {@code ssn|card}; also {@code email}, {@code phone},
     * {@code iban}), {@code deny} for {@code terms} and {@code domains}, {@code fields} for {@code schema}.
     */
    public static GuardrailPolicy policy(List<String> checks, String onError) {
        List<GuardrailPolicy.Check> list = new ArrayList<>();
        for (String spec : checks == null ? List.<String>of() : checks) {
            if (spec == null || spec.isBlank()) {
                continue;
            }
            String[] parts = spec.strip().split(":", 3);
            String kind = parts[0].strip();
            Map<String, String> options = Map.of();
            if (parts.length > 2 && !parts[2].isBlank()) {
                String option = switch (kind) {
                    case "personal-data" -> "classes";
                    case "schema" -> "fields";
                    default -> "deny";
                };
                options = Map.of(option, parts[2].strip().replace('|', ','));
            }
            list.add(new GuardrailPolicy.Check(BuiltinProvider.NAME, kind, GuardrailPolicy.GATEWAY,
                    parts.length > 1 && !parts[1].isBlank() ? parts[1].strip() : GuardrailPolicy.REFUSE, options));
        }
        return new GuardrailPolicy(GuardrailPolicy.VERSION, "", 1, list, onError);
    }

    /** Screens one text; the outcome carries the (possibly redacted) content. */
    public Guardrails.Outcome screen(String subject, String text) {
        Guardrails.Outcome outcome = Guardrails.apply(policy, GuardrailPolicy.GATEWAY, subject, text, providers, timeout, clock.instant());
        screened.incrementAndGet();
        String action = outcome.stopped() ? outcome.stopAction()
                : !Objects.equals(outcome.content(), text == null ? "" : text) ? GuardrailPolicy.REDACT : GuardrailPolicy.PASS;
        outcomes.computeIfAbsent(subject + "/" + action, k -> new AtomicLong()).incrementAndGet();
        return outcome;
    }

    /** The text to go on with: redacted when a check redacted it; throws when a check stopped it. */
    public String screenOrThrow(String subject, String text) {
        Guardrails.Outcome outcome = screen(subject, text);
        if (outcome.stopped()) {
            throw new GuardrailRefusedException(subject, outcome.stoppedBy(), outcome.stopAction());
        }
        return outcome.content();
    }

    /**
     * The prompt with its user messages, and its tool results when {@code toolResults}, screened; the same prompt when
     * nothing changed.
     */
    public Prompt screen(Prompt prompt, boolean toolResults) {
        List<Message> out = new ArrayList<>(prompt.getInstructions().size());
        boolean changed = false;
        for (Message m : prompt.getInstructions()) {
            Message next = m;
            if (m instanceof UserMessage user && user.getText() != null) {
                String text = screenOrThrow(PROMPT, user.getText());
                if (!text.equals(user.getText())) {
                    next = user.mutate().text(text).build();
                }
            } else if (toolResults && m instanceof ToolResponseMessage tool) {
                List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
                boolean any = false;
                for (ToolResponseMessage.ToolResponse r : tool.getResponses()) {
                    String data = r.responseData() == null ? "" : r.responseData();
                    String text = screenOrThrow(TOOL_RESULT, data);
                    any |= !text.equals(data);
                    responses.add(text.equals(data) ? r : new ToolResponseMessage.ToolResponse(r.id(), r.name(), text));
                }
                if (any) {
                    next = ToolResponseMessage.builder().responses(responses).metadata(tool.getMetadata()).build();
                }
            }
            changed |= next != m;
            out.add(next);
        }
        return changed ? prompt.mutate().messages(out).build() : prompt;
    }

    /** The response with each reply's text screened; the same response when nothing changed. */
    public ChatResponse screen(ChatResponse response) {
        if (response == null) {
            return null;
        }
        List<Generation> out = new ArrayList<>(response.getResults().size());
        boolean changed = false;
        for (Generation g : response.getResults()) {
            AssistantMessage reply = g.getOutput();
            Generation next = g;
            if (reply != null && reply.getText() != null && !reply.getText().isEmpty()) {
                String text = screenOrThrow(REPLY, reply.getText());
                if (!text.equals(reply.getText())) {
                    next = new Generation(reply.mutate().content(text).build(), g.getMetadata());
                }
            }
            changed |= next != g;
            out.add(next);
        }
        return changed ? new ChatResponse(out, response.getMetadata()) : response;
    }

    /** How many texts were screened. */
    public long screened() {
        return screened.get();
    }

    /** Outcomes by {@code <subject>/<action>}: {@code pass}, {@code redact}, {@code refuse}, {@code quarantine}. */
    public Map<String, Long> outcomes() {
        Map<String, Long> out = new java.util.TreeMap<>();
        outcomes.forEach((k, v) -> out.put(k, v.get()));
        return out;
    }

    /** The policy in force. */
    public GuardrailPolicy policy() {
        return policy;
    }
}
