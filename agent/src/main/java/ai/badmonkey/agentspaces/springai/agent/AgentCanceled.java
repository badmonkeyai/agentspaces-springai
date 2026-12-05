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
 * The terminal result of a cancelled served run (srad/agentspaces-springai-agent.md §3.5, SAA-A-06), carrying the
 * caller's reply tags.
 *
 * @param runId the run
 * @param agent the serving's name
 * @param by    who cancelled it
 */
public record AgentCanceled(String runId, String agent, String by) {
}
