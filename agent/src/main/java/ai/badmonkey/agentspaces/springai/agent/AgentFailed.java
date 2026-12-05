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
 * The terminal result of a served run that produced no output (SAA-S-06, S-09): it failed {@code max-attempts}
 * times, it produced a value of the wrong type, or it asked for input the serving cannot yet route. It carries the
 * caller's reply tag, so a {@link FleetAgent} fails at once with the reason instead of waiting for its timeout.
 *
 * @param runId  the run's id, {@code <serving>:<entry id>}
 * @param agent  the serving's name
 * @param reason what happened
 */
public record AgentFailed(String runId, String agent, String reason) {
}
