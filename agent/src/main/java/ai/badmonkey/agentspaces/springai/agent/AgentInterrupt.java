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

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * A served run waiting for an answer (srad/agentspaces-springai-agent.md §3.5, SAA-H-01): written into the checkpoint
 * space beside the run's interrupted checkpoint, for operators and desks, and read by whichever replica resumes the
 * run. It lives as long as the checkpoint: the desk's wait plus five minutes, or the interrupted lease without a desk.
 *
 * @param runId       the run
 * @param agent       the serving's name
 * @param sessionId   the run's session
 * @param path        where in the agent the interrupt was raised, as Spring AI Agent reports it
 * @param question    the interrupt's payload as text
 * @param payloadJson the payload as JSON, so an answerer can return it unchanged or corrected
 * @param answerType  the type the interrupt resumes with, or empty when unknown
 * @param shape       how an answer becomes a resume value: {@code same} (the payload is of the resume type),
 *                    {@code boolean}, {@code decision} (a desk's {@code Hitl.Decision}) or {@code value}
 * @param desk        the desk card asked, or empty
 * @param deskIssuer  the desk's issuer, whose decision alone counts, or empty
 * @param askId       the desk ask's invocation id, or empty
 * @param state       {@code waiting}, or {@code decided} once a desk decision became an {@link AgentResume}
 * @param onReject    what the desk's rejection does, as the serving said when the run was interrupted
 * @param replyTags   the tags the run's result carries back to its caller
 * @param asked       when the run was interrupted
 * @param questionId  this question's id, which an answer names in {@link AgentResume#decisionRef()}: the desk ask's
 *                    id when a desk was asked, else a fresh one; an answer naming another question is stale
 */
public record AgentInterrupt(String runId, String agent, String sessionId, String path, String question,
                             String payloadJson, String answerType, String shape, String desk, String deskIssuer,
                             String askId, String state, String onReject, Map<String, String> replyTags,
                             Instant asked, String questionId) {

    /** Waiting for an answer. */
    public static final String WAITING = "waiting";
    /** A desk decided; its answer is on its way as an {@link AgentResume}. */
    public static final String DECIDED = "decided";

    public AgentInterrupt {
        Objects.requireNonNull(runId, "runId");
        agent = agent == null ? "" : agent;
        sessionId = sessionId == null ? "" : sessionId;
        path = path == null ? "" : path;
        question = question == null ? "" : question;
        payloadJson = payloadJson == null ? "" : payloadJson;
        answerType = answerType == null ? "" : answerType;
        shape = shape == null ? "value" : shape;
        desk = desk == null ? "" : desk;
        deskIssuer = deskIssuer == null ? "" : deskIssuer;
        askId = askId == null ? "" : askId;
        state = state == null ? WAITING : state;
        onReject = onReject == null || onReject.isBlank() ? "fail" : onReject;
        replyTags = replyTags == null ? Map.of() : Map.copyOf(replyTags);
        questionId = questionId == null || questionId.isEmpty() ? askId : questionId;
    }

    /** The phase 6 shape: the question's id is the desk ask's, or none. */
    public AgentInterrupt(String runId, String agent, String sessionId, String path, String question,
                          String payloadJson, String answerType, String shape, String desk, String deskIssuer,
                          String askId, String state, String onReject, Map<String, String> replyTags, Instant asked) {
        this(runId, agent, sessionId, path, question, payloadJson, answerType, shape, desk, deskIssuer, askId, state,
                onReject, replyTags, asked, null);
    }

    /** This interrupt, decided. */
    public AgentInterrupt decided() {
        return new AgentInterrupt(runId, agent, sessionId, path, question, payloadJson, answerType, shape, desk,
                deskIssuer, askId, DECIDED, onReject, replyTags, asked, questionId);
    }
}
