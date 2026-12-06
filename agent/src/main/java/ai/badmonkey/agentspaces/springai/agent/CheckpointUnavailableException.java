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

import java.time.Duration;

/**
 * A run's newest checkpoint, named by its {@link AgentCheckpointHead}, did not become readable within the load wait:
 * its body has not arrived from any holder (SAA-Q-REL-03). The served agent lets the take lapse, so this replica or
 * another tries again; after {@code serve.max-attempts} such lapses it continues without that checkpoint.
 */
public final class CheckpointUnavailableException extends RuntimeException {

    private final String runId;
    private final long expected;
    private final long readable;

    CheckpointUnavailableException(String runId, long expected, long readable, Duration waited) {
        super("run " + runId + ": checkpoint seq " + expected + " has not arrived within " + waited
                + (readable > 0 ? " (seq " + readable + " is the newest readable)" : " (none is readable)"));
        this.runId = runId;
        this.expected = expected;
        this.readable = readable;
    }

    /** The run. */
    public String runId() {
        return runId;
    }

    /** The sequence number the run's head names. */
    public long expected() {
        return expected;
    }

    /** The newest readable checkpoint's sequence number, 0 when none is readable. */
    public long readable() {
        return readable;
    }
}
