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

import java.util.Objects;

/**
 * A cue to cancel a served run (srad/agentspaces-springai-agent.md §3.5, SAA-A-06), written into the serving's space.
 * The replica running it interrupts the run; a run waiting for an answer is cancelled by whichever replica takes the
 * cue. Either way the run's checkpoint, interrupt and desk ask are removed and the run answers {@link AgentCanceled}.
 *
 * @param runId  the run, when the canceller knows it, else empty
 * @param taskId the A2A task whose entry started the run, when the canceller knows that instead, else empty
 * @param agent  the serving's name
 * @param by     who cancels
 */
public record AgentCancel(String runId, String taskId, String agent, String by) {

    public AgentCancel {
        runId = runId == null ? "" : runId;
        taskId = taskId == null ? "" : taskId;
        Objects.requireNonNull(agent, "agent");
        by = by == null ? "" : by;
    }
}
