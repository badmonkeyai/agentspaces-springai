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

/**
 * Spring AI Agent on an AgentSpaces fleet. <b>Experimental</b>: Spring AI Agent is incubating (0.8.x) and merges
 * into Spring AI 3.0; this package follows it and may change in any release until then.
 *
 * <p>The design is {@code docs/systems-engineering/srad/agentspaces-springai-agent.md}: fleet agents (any card in
 * the group as an {@code Agent<I, O>}), served agents (a Spring AI Agent as a crash-safe take worker and a
 * function on its card), a space-backed checkpoint store with cross-replica resume, interrupts answered by a
 * caller or a HITL desk, and A2A. Only this module depends on Spring AI Agent (SAA-Q-MNT-01).
 */
package ai.badmonkey.agentspaces.springai.agent;
