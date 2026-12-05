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
package ai.badmonkey.agentspaces.examples.springai.desk;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The demo's model: triage reads the flight and the cause out of the traveller's words, as JSON. */
public final class DemoChatModel implements ChatModel {

    private static final Pattern FLIGHT = Pattern.compile("\\b([A-Z]{2}\\d{2,4})\\b");

    @Override
    public ChatOptions getOptions() {
        return ToolCallingChatOptions.builder().build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        String text = prompt.getInstructions().stream().filter(UserMessage.class::isInstance)
                .map(Message::getText).findFirst().orElse("");
        Matcher flight = FLIGHT.matcher(text);
        String trip = flight.find() ? flight.group(1) : "unknown";
        String cause = text.contains("storm") ? "storm" : text.contains("strike") ? "strike" : "disruption";
        return new ChatResponse(List.of(new Generation(new AssistantMessage(
                "{\"trip\":\"" + trip + "\",\"cause\":\"" + cause + "\"}"))));
    }
}
