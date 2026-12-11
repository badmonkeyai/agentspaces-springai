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
package ai.badmonkey.agentspaces.springai.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * {@code agentspaces.springai.guardrails.*} (srad/springai-callback-updates.md SCU-S-07): the guardrails a Spring AI
 * application applies to its model calls, off by default.
 *
 * @param enabled           whether guardrails run
 * @param checks            built-in checks as {@code kind[:action[:a|b]]}: {@code prompt-injection}, {@code personal-data:redact:card|email},
 *                          {@code terms}, {@code domains}; an action left out is {@code refuse}
 * @param onError           what a check that throws or times out yields: {@code refuse} or {@code pass}
 * @param screenToolResults whether tool results read back to the model are screened, where an injection can also hide.
 *                          Spring AI Agent's feature sees every tool result; a {@code ChatClient}'s advisor sees only the
 *                          tool results in the prompt it is given, not those of the model's own internal tool loop
 *                          (review finding 9, 2026-12-10)
 * @param screenReplies     whether the model's replies are screened (calls; a stream's reply is not)
 * @param timeout           how long one check may take
 * @param advisor           whether every auto-configured {@code ChatClient} gets the {@code GuardrailAdvisor}
 */
@ConfigurationProperties("agentspaces.springai.guardrails")
public record FleetGuardrailProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("prompt-injection") List<String> checks,
        @DefaultValue("refuse") String onError,
        @DefaultValue("true") boolean screenToolResults,
        @DefaultValue("false") boolean screenReplies,
        @DefaultValue("2s") Duration timeout,
        @DefaultValue("true") boolean advisor) {
}
