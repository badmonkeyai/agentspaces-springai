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
package ai.badmonkey.agentspaces.springai.memory;

import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import org.junit.jupiter.api.AfterAll;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.test.session.AbstractSessionRepositoryContractTests;

import java.time.Duration;

/**
 * Spring AI's own contract for every {@link SessionRepository}, run against {@link SpaceSessionRepository} over an
 * in-process space (srad/agentspaces-springai-agent.md SAA-M-02).
 */
class SpaceSessionRepositoryContractTest extends AbstractSessionRepositoryContractTests {

    private static final LocalSpace SPACE = LocalSpace.builder("sessions", PeerIdentity.generate().agent("host"))
            .build();
    private static final SpaceSessionRepository REPOSITORY = new SpaceSessionRepository(SPACE, Duration.ofHours(1));

    @Override
    protected SessionRepository createRepository() {
        return REPOSITORY;
    }

    @AfterAll
    static void close() {
        SPACE.close();
    }
}
