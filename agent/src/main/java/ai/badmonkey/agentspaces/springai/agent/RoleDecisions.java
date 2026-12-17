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

import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.connect.hitl.Hitl;
import ai.badmonkey.agentspaces.connect.hitl.RoleApprovals;
import ai.badmonkey.agentspaces.constraints.Constraint;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static ai.badmonkey.agentspaces.api.space.Matchers.eq;

/**
 * A role holder's side of a rule's approval (srad/springai-callback-updates.md §10.16, SCU-S-14): the questions waiting
 * for a role, and one call that approves, edits or rejects one of them. The decision goes into the rules' space under
 * the decider's own signature; the run's replicas turn it into the resume, and the rule gate where the entry is
 * written admits it, once, only because the decider holds the role. A console, a phone app or a script answers the
 * same way. No desk, quorum or ballot is involved: a desk's approvals are the desk application's to manage.
 */
public final class RoleDecisions {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private RoleDecisions() {
    }

    /**
     * The questions waiting for a holder of {@code role}.
     *
     * @param interrupts the space the serving keeps its interrupts in (its checkpoints' space)
     * @param role       the role, with or without its {@code role:} prefix
     * @return the waiting questions
     */
    public static List<AgentInterrupt> waiting(Space interrupts, String role) {
        String approver = role.startsWith(Constraint.ROLE_PREFIX) ? role : Constraint.ROLE_PREFIX + role;
        return interrupts.readAll(Template.of(AgentInterrupt.class).where("desk", eq(approver))
                .where("state", eq(AgentInterrupt.WAITING)), 1_000);
    }

    /**
     * Decides a waiting question.
     *
     * @param rules    the rules' space, as the decider's peer holds it
     * @param question the waiting question
     * @param by       who decides, for the record (the writer's signature is the proof)
     * @param approve  whether to approve
     * @param edits    fields of the draft to change, or empty (D14); the approval then binds to the edited draft
     * @param reason   why, or empty
     * @return the decision as written
     */
    public static Hitl.Decision decide(Space rules, AgentInterrupt question, String by, boolean approve,
                                       Map<String, Object> edits, String reason) {
        Objects.requireNonNull(question, "question");
        String role = Constraint.roleOf(question.desk());
        if (role.isEmpty()) {
            throw new IllegalArgumentException("the question waits for " + question.desk() + ", not a role: its desk decides");
        }
        JsonNode payload = JSON.readTree(question.payloadJson());
        Map<String, Object> draft = JSON.convertValue(payload.get("draft"), Map.class);
        String wireType = payload.path("wireType").asString("");
        return RoleApprovals.decide(rules, question.askId(), draft, wireType, role, approve, edits, by, reason,
                Duration.ofHours(1), InstantSource.system());
    }
}
