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

import ai.badmonkey.agentspaces.agent.remote.Refused;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A fleet call whose result the rule gate refused where it would be written: the worker answered {@link Refused}
 * (srad/springai-callback-updates.md §10.12). As a model's tool, {@link FleetRefusalFeature} turns it into the same
 * refusal the model reads from {@link FleetRulesFeature}, so the model can correct its call.
 */
public class FleetRefusedException extends FleetCallException {

    private final transient Refused refused;

    public FleetRefusedException(String agent, String entryId, Refused refused) {
        super("'" + agent + "' refused entry " + entryId + " (" + refused.kind() + "): " + refused.reason());
        this.refused = refused;
    }

    /** The worker's answer. */
    public Refused refused() {
        return refused;
    }

    /** The refusal as a tool result: {@code {"refused":true,"rule":...,"kind":...,"reason":...}}. */
    public String toolResult() {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("refused", true);
        answer.put("rule", refused.unit());
        answer.put("kind", refused.kind());
        answer.put("reason", refused.reason());
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(answer);
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            return "{\"refused\":true,\"kind\":\"" + refused.kind() + "\"}";
        }
    }
}
