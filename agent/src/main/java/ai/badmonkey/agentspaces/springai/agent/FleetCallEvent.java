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

import org.springframework.ai.agent.AgentEvent;

/**
 * What happened to one fleet call, published into the calling run's event stream (SAA-C-08). Events are an
 * observation channel: they report and never steer.
 *
 * @param path    the calling context's path
 * @param kind    what happened
 * @param action  the action called
 * @param agent   the agent that advertises it
 * @param entryId the written input's entry id, or empty before the write
 * @param detail  a short human-readable detail, or empty
 */
public record FleetCallEvent(String path, Kind kind, String action, String agent, String entryId, String detail)
        implements AgentEvent {

    /** The stages of a fleet call. */
    public enum Kind {
        /** The input entry was written. */
        WRITTEN,
        /**
         * A step run again after a resume found an earlier attempt's call (srad/springai-callback-updates.md SCU-S-10):
         * its result, used without calling again, or its input still pending, awaited instead of writing another.
         */
        REUSED,
        /** A worker claimed the input under a take lease. */
        CLAIMED,
        /** The worker's take lease lapsed and the input is on offer again. */
        REOFFERED,
        /** The result arrived. */
        COMPLETED,
        /** No result arrived in time. */
        TIMED_OUT,
        /** The unclaimed input was taken back, on a timeout or a cancel. */
        WITHDRAWN,
        /** The call was cancelled, by the run or by losing a parallel race. */
        CANCELLED,
        /** The served run stopped for an answer; the caller's run is interrupted in turn (SAA-C-07). */
        INTERRUPTED,
        /** The caller's answer was sent to the waiting served run (SAA-C-07). */
        RESUMED,
        /** The call failed before a result. */
        FAILED
    }
}
