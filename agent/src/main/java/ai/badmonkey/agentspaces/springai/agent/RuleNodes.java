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

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.constraints.ApprovalBinding;
import ai.badmonkey.agentspaces.constraints.ConstraintGate;
import ai.badmonkey.agentspaces.constraints.Event;
import org.springframework.ai.graph.Node;

import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Graph nodes that ask the fleet's rules (srad/springai-callback-updates.md SCU-S-05). {@link #check} dry-checks a draft
 * of the entry a later step will write against the rule gate (AS-052), records nothing, and returns a
 * {@link RuleCheck} for pure edges to route on. The rule, not the graph, says which drafts need a person.
 */
public final class RuleNodes {

    /** The decision when the peer runs no rule gate: a node that asks a rule cannot answer without one. */
    static final ConstraintGate.Decision NO_GATE = ConstraintGate.Decision.refuse(ConstraintGate.Decision.BOOK_MISSING, "", "",
            "no rule gate on this peer: set agentspaces.rules.gate=true");

    private RuleNodes() {
    }

    /**
     * A node that dry-checks {@code draftOf(input)} with the group's rule gate.
     *
     * @param name      the node's name
     * @param inputType the node's input type
     * @param group     the group whose binder holds the gate
     * @param draftOf   the draft of the entry the rule judges, without its approval
     */
    public static <I> Node<I, RuleCheck<I>> check(String name, Class<I> inputType, AgentSpaces.GroupContext group,
                                                  Function<I, ?> draftOf) {
        Objects.requireNonNull(group, "group");
        return check(name, inputType, () -> group.binder().constraintGate(), draftOf, null);
    }

    /**
     * A node that dry-checks {@code draftOf(input)} with a gate.
     *
     * @param name      the node's name
     * @param inputType the node's input type
     * @param gate      the gate; null from the supplier refuses ({@code rule-book-missing}), since nothing can say
     * @param draftOf   the draft of the entry the rule judges, without its approval
     * @param wireType  the type the gate judges it as, or null for the draft's class
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <I> Node<I, RuleCheck<I>> check(String name, Class<I> inputType, Supplier<ConstraintGate> gate,
                                                  Function<I, ?> draftOf, String wireType) {
        Objects.requireNonNull(gate, "gate");
        Objects.requireNonNull(draftOf, "draftOf");
        Class<RuleCheck<I>> out = (Class<RuleCheck<I>>) (Class) RuleCheck.class;
        return Node.builder(name).inputType(inputType).outputType(out).action(input -> {
            Object draft = Objects.requireNonNull(draftOf.apply(input), "draft");
            String wire = wireType == null ? draft.getClass().getName() : wireType;
            ConstraintGate g = gate.get();
            ConstraintGate.Decision d = g == null ? NO_GATE : g.check(draft, wire, Map.of(), Event.Kind.WRITTEN);
            return new RuleCheck<>(input, draft, wire, d);
        }).build();
    }

    /**
     * The step where a person decides a draft the rule did not admit (srad/springai-callback-updates.md SCU-S-11): an
     * interrupt from the {@link RuleCheck} to a {@link RuleApproval}. The rule names who decides. A desk is asked
     * about this very draft and manages the approval as it likes (SCU-S-06). For a role, a holder of it approves, edits
     * or rejects it with a decision in the rules' space, and no desk is involved (§10.16, SCU-S-12). Route
     * {@link RuleCheck#needsApproval()} here; {@link RuleApproval#approved()} then says how to go on.
     *
     * @param name      the node's name
     * @param inputType the type the rule check judged ({@code RuleCheck<I>}'s {@code I})
     * @param <I>       that type
     * @return the node
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <I> Node<RuleCheck<I>, RuleApproval> approve(String name, Class<I> inputType) {
        Objects.requireNonNull(inputType, "inputType");
        Class<RuleCheck<I>> in = (Class<RuleCheck<I>>) (Class) RuleCheck.class;
        return org.springframework.ai.agent.graph.builtins.AgentNodes.interrupt(name, in, RuleApproval.class, check -> check);
    }

    /** The question a desk is asked about a draft: the requester's own words, never a model's. */
    static String question(RuleCheck<?> check) {
        String type = Event.simpleName(check.wireType());
        return "Approve " + type + " " + ApprovalBinding.argumentsOf(check.draft(), check.wireType())
                + (check.decision().reason().isBlank() ? "" : "? (" + check.decision().reason() + ")");
    }
}
