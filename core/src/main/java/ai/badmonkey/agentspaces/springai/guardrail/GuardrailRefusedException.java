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

package ai.badmonkey.agentspaces.springai.guardrail;

/**
 * A guardrail stopped a prompt, a tool result or a reply (srad/springai-callback-updates.md SCU-S-01, Q-05). It names
 * what was screened, the check and its action, and never the content.
 */
public class GuardrailRefusedException extends RuntimeException {

    private final String subject;
    private final String check;
    private final String action;

    public GuardrailRefusedException(String subject, String check, String action) {
        super("guardrail " + check + " stopped the " + subject + " (" + action + ")");
        this.subject = subject;
        this.check = check;
        this.action = action;
    }

    /** What was screened: {@link FleetGuardrails#PROMPT}, {@link FleetGuardrails#TOOL_RESULT} or {@link FleetGuardrails#REPLY}. */
    public String subject() {
        return subject;
    }

    /** The check that stopped it, {@code <provider>/<kind>}. */
    public String check() {
        return check;
    }

    /** {@code refuse} or {@code quarantine}. */
    public String action() {
        return action;
    }
}
