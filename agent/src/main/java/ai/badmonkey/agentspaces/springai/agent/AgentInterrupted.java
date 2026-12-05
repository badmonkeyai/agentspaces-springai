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

/**
 * The result of a served run that stopped for an answer (srad/agentspaces-springai-agent.md §3.5, SAA-H-01): it
 * completes the run's take, carrying the caller's reply tags, so a fleet caller or the A2A gateway sees the run
 * waiting. The run continues when an {@link AgentResume} for it arrives, from the caller or from the desk.
 *
 * @param runId       the waiting run
 * @param agent       the serving's name
 * @param question    the interrupt's payload as text
 * @param answerType  the type the answer must decode to, or empty when unknown
 * @param payloadJson the payload as JSON, which a caller can return unchanged or corrected
 * @param answerFrom  who answers: {@code desk} when a desk was asked, else {@code caller}
 * @param desk        the desk card asked, or empty
 * @param questionId  the question's id, which an answer names in {@link AgentResume#decisionRef()}, or empty
 */
public record AgentInterrupted(String runId, String agent, String question, String answerType, String payloadJson,
                               String answerFrom, String desk, String questionId) {

    public AgentInterrupted {
        questionId = questionId == null ? "" : questionId;
    }

    /** The phase 6 shape, with no question id. */
    public AgentInterrupted(String runId, String agent, String question, String answerType, String payloadJson,
                            String answerFrom, String desk) {
        this(runId, agent, question, answerType, payloadJson, answerFrom, desk, "");
    }
}
