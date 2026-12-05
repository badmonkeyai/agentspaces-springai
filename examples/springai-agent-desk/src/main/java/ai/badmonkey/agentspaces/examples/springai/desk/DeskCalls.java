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
package ai.badmonkey.agentspaces.examples.springai.desk;

import ai.badmonkey.agentspaces.springai.agent.FleetAgents;

import java.time.Duration;

/** Helpers for calling the desk. */
public final class DeskCalls {

    private DeskCalls() {
    }

    /** Waits until a replica's card offers the desk. */
    public static void awaitCard(FleetAgents agents, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (agents.producing(DeskFleet.Rebooking.class).isEmpty()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("no replica offered " + DeskFleet.SERVING + " within " + timeout);
            }
            Thread.sleep(100);
        }
    }
}
