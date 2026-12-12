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
    private static final ThreadLocal<String> RUN = new ThreadLocal<>();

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
        return forRequest(requester, null, call);
    }

    /**
     * Runs a model call on behalf of a requester and its run.
     *
     * @param requester the requester a {@code ModelRequest} named, or null
     * @param run       the caller's run a {@code ModelRequest} named, or null
     * @param call      the call
     * @param <T>       its result
     * @return the call's result
     */
    public static <T> T forRequest(String requester, String run, Supplier<T> call) {
        String previous = REQUESTER.get();
        String previousRun = RUN.get();
        REQUESTER.set(requester);
        RUN.set(run);
        try {
            return call.get();
        } finally {
            restore(REQUESTER, previous);
            restore(RUN, previousRun);
        }
    }

    private static void restore(ThreadLocal<String> local, String previous) {
        if (previous == null) {
            local.remove();
        } else {
            local.set(previous);
        }
    }

    /**
     * Runs a model call inside a run: the call's usage, and the {@code ModelRequest.run} a fleet call carries, name
     * this run rather than the take the thread holds. A served run that resumes after an interrupt holds the take of
     * its answer, not of its input, so only the run's own id names it on every attempt.
     *
     * @param run  the run's id ({@code <serving>:<entry id>}), or null to leave the binding as it is
     * @param call the call
     * @param <T>  its result
     * @return the call's result
     */
    public static <T> T forRun(String run, Supplier<T> call) {
        if (run == null || run.isBlank()) {
            return call.get();
        }
        String previousRun = RUN.get();
        RUN.set(run);
        try {
            return call.get();
        } finally {
            restore(RUN, previousRun);
        }
    }

    /** The run a model call made now belongs to: the bound run, else the take's ({@link #takeRun()}); empty for none. */
    public static String callerRun() {
        return run().orElseGet(UsageAttribution::takeRun);
    }

    /** The caller's run bound on this thread, if any: the run a served fleet model call was made in. */
    public static Optional<String> run() {
        return Optional.ofNullable(RUN.get()).filter(r -> !r.isBlank());
    }

    /**
     * The run the current take is: {@code <agent>:<entry id>}, the id a served Spring AI Agent run has on every
     * replica; empty outside a take.
     */
    public static String takeRun() {
        return ai.badmonkey.agentspaces.agent.TakeContext.current()
                .map(t -> t.agent().localName() + ":" + t.entryId()).orElse("");
    }

    /** The requester bound on this thread, if any. */
    public static Optional<String> requester() {
        return Optional.ofNullable(REQUESTER.get()).filter(r -> !r.isBlank());
    }
}
