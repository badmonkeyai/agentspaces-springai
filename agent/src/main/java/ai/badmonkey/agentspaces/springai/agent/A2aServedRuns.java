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

import ai.badmonkey.agentspaces.a2a.A2aMessages;
import ai.badmonkey.agentspaces.a2a.A2aRunProtocol;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.Template;

import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Served Spring AI Agent runs as A2A task states (srad/agentspaces-springai-agent.md §3.10, SAA-A-04 to A-06), for the
 * gateway's typed action binding: {@link AgentCanceled} is {@code canceled}, {@link AgentFailed} is {@code failed}
 * with its reason, and {@link AgentInterrupted} is {@code input-required} when the caller may answer, or
 * {@code working} with "waiting for approval" when only a desk may. A caller's answer becomes the run's
 * {@link AgentResume}; a cancel becomes an {@link AgentCancel}. Every record is found by its {@code a2a.task} tag.
 */
public final class A2aServedRuns implements A2aRunProtocol {

    private static final Lease CUE_LEASE = Lease.of(Duration.ofMinutes(10));

    @Override
    public Optional<Outcome> outcome(Space space, String taskId) {
        List<? extends Space.Entry<AgentCanceled>> canceled =
                space.readAllEntries(tagged(AgentCanceled.class, taskId), 1);
        if (!canceled.isEmpty()) {
            return Optional.of(new Outcome(A2aMessages.States.CANCELED, "canceled by " + canceled.get(0).value().by(),
                    Map.of()));
        }
        List<? extends Space.Entry<AgentFailed>> failed = space.readAllEntries(tagged(AgentFailed.class, taskId), 1);
        if (!failed.isEmpty()) {
            return Optional.of(new Outcome(A2aMessages.States.FAILED, failed.get(0).value().reason(), Map.of()));
        }
        return waiting(space, taskId).map(interrupted -> {
            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("agentspaces.runId", interrupted.runId());
            metadata.put("agentspaces.answerType", interrupted.answerType());
            metadata.put("agentspaces.payload", interrupted.payloadJson());
            metadata.put("agentspaces.answerFrom", interrupted.answerFrom());
            if (!interrupted.desk().isEmpty()) {
                metadata.put("agentspaces.desk", interrupted.desk());
            }
            // a desk or a role decides (§10.16): the A2A caller waits, and does not answer
            if (interrupted.answerFrom().equals("desk")
                    || ai.badmonkey.agentspaces.constraints.Constraint.namesRole(interrupted.answerFrom())) {
                return new Outcome(A2aMessages.States.WORKING, "waiting for approval at " + interrupted.desk()
                        + ": " + interrupted.question(), metadata);
            }
            return new Outcome(A2aMessages.States.INPUT_REQUIRED, interrupted.question(), metadata);
        });
    }

    @Override
    public void answer(Space space, String taskId, String valueJson, Map<String, String> tags) {
        AgentInterrupted interrupted = waiting(space, taskId).orElseThrow(() ->
                new IllegalStateException("task " + taskId + " has no run waiting for an answer"));
        space.write(new AgentResume(interrupted.runId(), interrupted.agent(), valueJson, interrupted.questionId()),
                CUE_LEASE, tags);
        // the task works again: the question it showed is answered
        space.take(tagged(AgentInterrupted.class, taskId).where("runId", Matchers.eq(interrupted.runId())),
                Lease.of(Duration.ofSeconds(30)), Duration.ZERO).ifPresent(space::complete);
    }

    @Override
    public boolean cancel(Space space, String taskId, String caller) {
        String agent = waiting(space, taskId).map(AgentInterrupted::agent).orElse("");
        String runId = waiting(space, taskId).map(AgentInterrupted::runId).orElse("");
        space.write(new AgentCancel(runId, taskId, agent, caller), CUE_LEASE,
                Map.of(FleetAgentServer.TASK_TAG, taskId));
        return true;
    }

    /** The newest question a task's run asked, still unanswered. */
    private static Optional<AgentInterrupted> waiting(Space space, String taskId) {
        return space.readAllEntries(tagged(AgentInterrupted.class, taskId), 16).stream()
                .max(Comparator.comparing(e -> e.issued()))
                .map(Space.Entry::value);
    }

    private static <T> Template<T> tagged(Class<T> type, String taskId) {
        return Template.of(type).whereTag(FleetAgentServer.TASK_TAG, Matchers.eq(taskId));
    }
}
