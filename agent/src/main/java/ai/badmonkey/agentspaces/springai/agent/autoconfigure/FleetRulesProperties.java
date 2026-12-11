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

package ai.badmonkey.agentspaces.springai.agent.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code agentspaces.springai.rules.*} (srad/springai-callback-updates.md SCU-S-07).
 *
 * @param toolCheck whether a {@code FleetRulesFeature} over the group's rule gate is created and put on every served
 *                  agent; register the tools it checks on the bean ({@code tool(name, argsType, draftOf)})
 */
@ConfigurationProperties("agentspaces.springai.rules")
public record FleetRulesProperties(@DefaultValue("false") boolean toolCheck) {
}
