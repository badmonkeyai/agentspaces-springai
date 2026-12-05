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
package ai.badmonkey.agentspaces.springai.agent.checkpoint;

import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import ai.badmonkey.agentspaces.springai.agent.SpaceCheckpointStore;
import org.junit.jupiter.api.AfterEach;
import org.springframework.ai.agent.checkpoint.CheckpointStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** SAA-Q-TST-02: the space store passes the same contract as Spring AI Agent's own stores. */
class SpaceCheckpointStoreContractTest extends AbstractCheckpointStoreContractTest {

    private final List<LocalSpace> spaces = new ArrayList<>();

    @Override
    protected CheckpointStore newStore() {
        LocalSpace space = LocalSpace.builder("checkpoints", PeerIdentity.generate().agent("host")).build();
        spaces.add(space);
        return new SpaceCheckpointStore(space, "desk", "fp", "1.0.0", "0.8.0", path -> "", writer -> true,
                Duration.ofHours(1), 64L * 1024 * 1024);
    }

    @AfterEach
    void close() {
        spaces.forEach(LocalSpace::close);
    }
}
