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

import java.util.Map;

/**
 * The answer to a rule's approval interrupt (srad/springai-callback-updates.md SCU-S-06): the desk ask's id, which the
 * entry carries in its {@code approval} field (or {@code aspace.approval} tag) so the rule gate finds the decision, and
 * whether the desk approved. An approval binds to the draft the desk was asked about: an entry with other fields is
 * refused ({@code approval-mismatch}), and the approval runs once across the fleet.
 *
 * @param approvalId the desk ask's invocation id
 * @param approved   whether the desk approved
 * @param by         who decided
 * @param reason     the desk's reason, if any
 * @param amended    the fields the approver changed, empty when they approved the draft as it was (§10.16, SCU-S-13)
 */
public record RuleApproval(String approvalId, boolean approved, String by, String reason, Map<String, Object> amended) {

    public RuleApproval {
        approvalId = approvalId == null ? "" : approvalId;
        by = by == null ? "" : by;
        reason = reason == null ? "" : reason;
        amended = amended == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(amended));
    }

    /** An approval that changed nothing. */
    public RuleApproval(String approvalId, boolean approved, String by, String reason) {
        this(approvalId, approved, by, reason, Map.of());
    }

    /**
     * A field as approved (srad/springai-callback-updates.md SCU-S-13): the approver's edit when they changed it, else
     * the draft's own value. The approval binds to the edited draft, so the step that writes the entry uses these.
     *
     * @param field   the draft's field
     * @param drafted the draft's value
     * @return the value to write
     */
    public Object orDraft(String field, Object drafted) {
        return amended.containsKey(field) ? amended.get(field) : drafted;
    }
}
