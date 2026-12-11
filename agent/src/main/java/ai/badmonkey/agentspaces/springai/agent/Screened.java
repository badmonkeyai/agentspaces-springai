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

/**
 * A screen node's result (srad/springai-callback-updates.md SCU-S-03): the input, whether it passed, the text to go on
 * with (redacted when a check redacted it), and, when stopped, the check and its action. Never the refused content's
 * reason in the model's words: a graph routes on {@link #passed()} with a pure edge.
 *
 * @param input  the node's input
 * @param passed whether every check passed (a redaction passes)
 * @param text   the screened text
 * @param check  the check that stopped it, or empty
 * @param action {@code pass}, {@code redact}, {@code refuse} or {@code quarantine}
 * @param <I>    the input type
 */
public record Screened<I>(I input, boolean passed, String text, String check, String action) {
}
