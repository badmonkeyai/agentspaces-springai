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
 * A replica's refusal to continue a run whose checkpoint its build cannot continue (§3.9, SAA-K-06): it writes this,
 * names the first difference, and lets its take lapse so a compatible replica can take the run. The run's lapses are
 * counted; at {@code incompatible-attempts} the run ends with {@link AgentFailed} (SAA-K-09). Tagged
 * {@code aspace.run=<runId>} and removed with the run's checkpoints.
 *
 * @param runId             the run
 * @param agent             the serving's name
 * @param replica           the refusing peer
 * @param localVersion      its agent version
 * @param localFrom         its compatibility floor
 * @param checkpointVersion the version that wrote the checkpoint
 * @param reason            the first difference found
 * @param atMillis          when, epoch milliseconds
 */
public record AgentLapse(String runId, String agent, String replica, String localVersion, String localFrom,
                         String checkpointVersion, String reason, long atMillis) {
}
