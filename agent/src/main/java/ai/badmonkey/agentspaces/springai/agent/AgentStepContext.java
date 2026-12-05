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

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;

/**
 * One step of a served run as an observation (srad/agentspaces-springai-agent.md SAA-O-01): a graph node, a model
 * call or a tool call, named {@value #NAME}, with the serving, the kind and the step's name as low-cardinality keys and
 * the run id and the step's path as high-cardinality ones. No payload is ever recorded.
 */
public final class AgentStepContext extends Observation.Context {

    /** The observation's name. */
    public static final String NAME = "agentspaces.agent.step";

    private final String serving;
    private final String kind;
    private final String step;
    private final String runId;

    public AgentStepContext(String serving, String kind, String step, String runId, String path) {
        this.serving = serving;
        this.kind = kind;
        this.step = step;
        this.runId = runId;
        setName(NAME);
        setContextualName(kind + " " + step);
        addLowCardinalityKeyValue(KeyValue.of("agentspaces.serving", serving));
        addLowCardinalityKeyValue(KeyValue.of("agentspaces.step.kind", kind));
        addLowCardinalityKeyValue(KeyValue.of("agentspaces.step.name", step));
        addHighCardinalityKeyValue(KeyValue.of("agentspaces.run.id", runId));
        addHighCardinalityKeyValue(KeyValue.of("agentspaces.step.path", path == null ? "" : path));
    }

    public String serving() {
        return serving;
    }

    public String kind() {
        return kind;
    }

    public String step() {
        return step;
    }

    public String runId() {
        return runId;
    }
}
