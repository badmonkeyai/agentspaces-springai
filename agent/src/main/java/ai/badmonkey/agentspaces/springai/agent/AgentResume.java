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
 * The answer that continues an interrupted served run (srad/agentspaces-springai-agent.md §3.5, SAA-H-02, H-03):
 * written into the serving's space, by a caller, or by the replica that saw the desk decide. Every replica serving the
 * agent takes it; the taker loads the run's checkpoint and resumes the run with the value. A value that does not
 * decode to the interrupt's answer type answers {@link AgentFailed} and leaves the run waiting for a corrected answer.
 *
 * @param runId       the run to continue
 * @param agent       the serving's name
 * @param valueJson   the answer as JSON
 * @param decisionRef the question answered ({@link AgentInterrupt#questionId()}): the desk ask's invocation id when a
 *                    desk answered; empty from a client that does not name it, which answers whatever is asked
 */
public record AgentResume(String runId, String agent, String valueJson, String decisionRef) {

    public AgentResume {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(agent, "agent");
        valueJson = valueJson == null ? "null" : valueJson;
        decisionRef = decisionRef == null ? "" : decisionRef;
    }
}
