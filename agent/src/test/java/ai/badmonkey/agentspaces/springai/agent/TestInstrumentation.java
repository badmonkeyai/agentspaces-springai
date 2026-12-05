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

import ai.badmonkey.agentspaces.api.observation.AgentSpacesInstrumentation;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The observe-and-wrap contract of {@code MicrometerAgentSpacesInstrumentation} (AS-128) over any registry, for
 * tests: an observation named by its context, started with its scope open around the work; {@code wrap} carrying the
 * caller's current observation into work run later on another thread.
 */
final class TestInstrumentation implements AgentSpacesInstrumentation {

    private final ObservationRegistry registry;

    TestInstrumentation(ObservationRegistry registry) {
        this.registry = registry;
    }

    @Override
    public <C extends Observation.Context, T> T observe(Supplier<C> context, Function<? super C, T> work) {
        C observed = context.get();
        String name = observed.getName() == null ? "agentspaces.work" : observed.getName();
        Observation observation = Observation.createNotStarted(name, () -> observed, registry).start();
        try (Observation.Scope ignored = observation.openScope()) {
            return work.apply(observed);
        } catch (RuntimeException | Error e) {
            observation.error(e);
            throw e;
        } finally {
            observation.stop();
        }
    }

    @Override
    public <T> Supplier<T> wrap(Supplier<T> work) {
        Observation current = registry.getCurrentObservation();
        if (current == null) {
            return work;
        }
        return () -> {
            try (Observation.Scope ignored = current.openScope()) {
                return work.get();
            }
        };
    }
}
