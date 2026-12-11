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

/**
 * What a rule says about a draft before a graph acts on it (srad/springai-callback-updates.md SCU-S-05): the node's
 * input, the draft of the entry the rule judges, the type it is judged as, and the gate's decision. A graph routes
 * {@link #admitted()} straight on, and {@link #needsApproval()} to an {@code AgentNodes.interrupt} whose answer type
 * is {@link RuleApproval}: the interrupt bridge then asks the rule's desk about this very draft.
 *
 * @param input    the node's input
 * @param draft    the entry as it will be written, without its approval
 * @param wireType the type the gate judges it as
 * @param decision the gate's dry-check decision
 * @param <I>      the input type
 */
public record RuleCheck<I>(I input, Object draft, String wireType, ConstraintGate.Decision decision) {

    /** The rule admits the draft as it is. */
    public boolean admitted() {
        return decision != null && decision.admitted();
    }

    /** Only a person's approval, bound to this draft, would let it through. */
    public boolean needsApproval() {
        return decision != null && ConstraintGate.Decision.APPROVAL_REQUIRED.equals(decision.kind());
    }

    /** Refused for a reason no approval lifts. */
    public boolean refused() {
        return !admitted() && !needsApproval();
    }

    /** The desk the rule names, or empty. */
    public String desk() {
        return decision == null ? "" : decision.desk();
    }
}
