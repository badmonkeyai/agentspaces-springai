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
 * One checkpoint of a served run in the checkpoint space (srad/agentspaces-springai-agent.md §3.4, SAA-K-01): the
 * Spring AI Agent {@code ResumeState} as JSON, with what a replica needs to decide whether its build can continue the
 * run (§3.9). Tagged {@code aspace.run=<runId>}; one live checkpoint per run once a write settles, the highest
 * {@code seq} winning.
 *
 * @param runId        the run, {@code <serving>:<entry id>}
 * @param agent        the serving's name
 * @param seq          strictly increasing per run
 * @param attempt      which start of the run wrote it: 1, then one more per resume
 * @param fingerprint  the writer's graph fingerprint
 * @param agentVersion the writer's {@code AgentServing.version}
 * @param resumePath   the resume state's names, root first, joined by {@code /}
 * @param resumeSchema the output type of the step the path ends at, when the writer could tell, else empty
 * @param format       {@code saa/<version>;jackson3-json}: how {@code body} is written (SAA-F-01)
 * @param state        {@code active} or {@code interrupted}
 * @param body         the {@code ResumeState} as JSON; a space with bulk payloads escalates a large one (AS-077)
 * @param writtenMillis when it was written, epoch milliseconds
 */
public record AgentCheckpoint(String runId, String agent, long seq, int attempt, String fingerprint,
                              String agentVersion, String resumePath, String resumeSchema, String format, String state,
                              byte[] body, long writtenMillis) {

    /** A run that is running. */
    public static final String ACTIVE = "active";
    /** A run waiting for an answer (phase 6). */
    public static final String INTERRUPTED = "interrupted";

    public AgentCheckpoint {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(body, "body");
        resumePath = resumePath == null ? "" : resumePath;
        resumeSchema = resumeSchema == null ? "" : resumeSchema;
    }
}
