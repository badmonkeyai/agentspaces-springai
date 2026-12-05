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
import java.util.Objects;

/**
 * Where and how served agents keep their checkpoints (srad/agentspaces-springai-agent.md §3.4, §3.9, appendix C).
 *
 * @param space                the checkpoint space's name in the group
 * @param lease                an active checkpoint's lease
 * @param interruptedLease     an interrupted run's checkpoint lease when no desk is named (phase 6)
 * @param maxBytes             the largest checkpoint body accepted
 * @param incompatibleAttempts lapses for an incompatible build before the run ends with {@link AgentFailed}
 * @param loadTimeout          how long an answer waits for its run's interrupt and checkpoint to reach this replica
 *                             (SAA-Q-REL-04), capped at half the serving's lease
 */
public record CheckpointSettings(String space, Duration lease, Duration interruptedLease, long maxBytes,
                                 int incompatibleAttempts, Duration loadTimeout) {

    public CheckpointSettings {
        Objects.requireNonNull(space, "space");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(interruptedLease, "interruptedLease");
        Objects.requireNonNull(loadTimeout, "loadTimeout");
        if (maxBytes < 1 || incompatibleAttempts < 1) {
            throw new IllegalArgumentException("checkpoint max-bytes and incompatible-attempts must be positive");
        }
    }

    /** The 0.8.0 phase 3 shape, with the default load timeout. */
    public CheckpointSettings(String space, Duration lease, Duration interruptedLease, long maxBytes,
                              int incompatibleAttempts) {
        this(space, lease, interruptedLease, maxBytes, incompatibleAttempts, DEFAULT_LOAD_TIMEOUT);
    }

    /** The default load timeout, 30 s. */
    public static final Duration DEFAULT_LOAD_TIMEOUT = Duration.ofSeconds(30);

    /** The defaults: space {@code checkpoints}, 1 h, 7 d, 64 MiB, 5, 30 s. */
    public static CheckpointSettings defaults() {
        return new CheckpointSettings("checkpoints", Duration.ofHours(1), Duration.ofDays(7), 64L * 1024 * 1024, 5,
                DEFAULT_LOAD_TIMEOUT);
    }

    public CheckpointSettings withSpace(String space) {
        return new CheckpointSettings(space, lease, interruptedLease, maxBytes, incompatibleAttempts, loadTimeout);
    }

    public CheckpointSettings withIncompatibleAttempts(int attempts) {
        return new CheckpointSettings(space, lease, interruptedLease, maxBytes, attempts, loadTimeout);
    }

    public CheckpointSettings withLoadTimeout(Duration timeout) {
        return new CheckpointSettings(space, lease, interruptedLease, maxBytes, incompatibleAttempts, timeout);
    }
}
