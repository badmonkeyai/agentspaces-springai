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
 * The newest checkpoint a run has written (srad/agentspaces-springai-agent.md SAA-Q-REL-03, §10.15). A checkpoint
 * whose body the space escalated to the content swarm or the block exchange stays invisible to a replica until the
 * body arrives, and a read cannot tell such a checkpoint from none. The head is small, so it always travels inline:
 * a replica that sees a head newer than every checkpoint it can read knows to wait for the body instead of re-running
 * the steps it covers. Tagged {@code aspace.run} like the checkpoint, written with it, and superseded with it.
 *
 * @param runId         the run
 * @param agent         the serving's name
 * @param seq           the newest checkpoint's sequence number
 * @param writtenMillis when it was written, on the writer's clock
 */
public record AgentCheckpointHead(String runId, String agent, long seq, long writtenMillis) {

    public AgentCheckpointHead {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(agent, "agent");
    }
}
