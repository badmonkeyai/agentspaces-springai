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
package ai.badmonkey.agentspaces.springai.usage;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Who a model call is made for when the agent making it is not the one that asked: the fleet model service calls its
 * provider for a {@code ModelRequest}'s requester, and fleet usage records that requester (srad/agentspaces-springai-
 * agent.md §10.5). Bound on the calling thread for the duration of the call.
 */
public final class UsageAttribution {

    private static final ThreadLocal<String> REQUESTER = new ThreadLocal<>();

    private UsageAttribution() {
    }

    /**
     * Runs a model call on behalf of a requester.
     *
     * @param requester the requester a {@code ModelRequest} named, or null
     * @param call      the call
     * @param <T>       its result
     * @return the call's result
     */
    public static <T> T forRequester(String requester, Supplier<T> call) {
        String previous = REQUESTER.get();
        REQUESTER.set(requester);
        try {
            return call.get();
        } finally {
            if (previous == null) {
                REQUESTER.remove();
            } else {
                REQUESTER.set(previous);
            }
        }
    }

    /** The requester bound on this thread, if any. */
    public static Optional<String> requester() {
        return Optional.ofNullable(REQUESTER.get()).filter(r -> !r.isBlank());
    }
}
