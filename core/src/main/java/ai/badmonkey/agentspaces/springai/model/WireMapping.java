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
package ai.badmonkey.agentspaces.springai.model;

import ai.badmonkey.agentspaces.springai.model.wire.WireGeneration;
import ai.badmonkey.agentspaces.springai.model.wire.WireMedia;
import ai.badmonkey.agentspaces.springai.model.wire.WireMessage;
import ai.badmonkey.agentspaces.springai.model.wire.WireOptions;
import ai.badmonkey.agentspaces.springai.model.wire.WirePart;
import ai.badmonkey.agentspaces.springai.model.wire.WirePayload;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolCall;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolDefinition;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolResponse;
import ai.badmonkey.agentspaces.springai.model.wire.WireUsage;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.MimeType;

import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts between Spring AI's model types and the wire records. The caller
 * side maps a {@code Prompt} out and a {@code ChatResponse} back in; the server
 * side does the reverse. Tool definitions travel so the server's model can ask
 * for tool calls, but a server rebuilds them as definition-only callbacks that
 * refuse to run: in Spring AI 2.0 a {@code ChatModel} call never executes tools,
 * and the caller's own tool loop runs them.
 *
 * <p>Messages keep their Spring AI 2.1 parts (srad/agentspaces-springai-agent.md SAA-M-10, after spring-ai-2.md
 * §10.1-10.2). The flat fields are always written, so a reader without parts sees the message as before; {@code parts}
 * is filled only when the flat fields would lose something: a reasoning or unknown part, a payload or attributes on
 * any part (streaming's part index among them), more than one text part, or an order other than text, tool calls,
 * media. A reader that finds parts rebuilds the message from them. A tool result's error flag and non-text content
 * travel on its {@code WireToolResponse}.
 */
public final class WireMapping {

    private WireMapping() {
    }

    // ---------------------------------------------------------------- messages

    /** Maps a message to the wire. */
    public static WireMessage toWire(Message message) {
        Map<String, String> metadata = stringMetadata(message.getMetadata());
        List<WirePart> parts = parts(message);
        return switch (message) {
            case UserMessage user -> new WireMessage("user", user.getText(), List.of(), List.of(),
                    media(user.getMedia()), metadata, parts);
            case SystemMessage system -> new WireMessage("system", system.getText(), List.of(),
                    List.of(), List.of(), metadata, parts);
            case AssistantMessage assistant -> new WireMessage("assistant", assistant.getText(),
                    assistant.getToolCalls().stream().map(WireMapping::toWire).toList(),
                    List.of(), media(assistant.getMedia()), metadata, parts);
            case ToolResponseMessage tool -> new WireMessage("tool", null, List.of(),
                    tool.getResults().stream().map(WireMapping::toWire).toList(),
                    List.of(), metadata, parts);
            default -> new WireMessage(message.getMessageType().getValue(), message.getText(),
                    List.of(), List.of(), List.of(), metadata, parts);
        };
    }

    /** Maps a wire message back. */
    public static Message fromWire(WireMessage message) {
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        if (!message.parts().isEmpty() && !"system".equals(message.role())) {
            List<MessagePart> parts = message.parts().stream().map(WireMapping::fromWire).toList();
            return switch (message.role()) {
                case "assistant" -> AssistantMessage.builder().parts(parts).properties(metadata).build();
                case "tool" -> ToolResponseMessage.builder().parts(parts).metadata(metadata).build();
                default -> UserMessage.builder().parts(parts).metadata(metadata).build();
            };
        }
        return switch (message.role()) {
            case "system" -> SystemMessage.builder().text(text(message)).metadata(metadata).build();
            case "assistant" -> AssistantMessage.builder()
                    .content(message.text())
                    .properties(metadata)
                    .toolCalls(message.toolCalls().stream()
                            .map(c -> new AssistantMessage.ToolCall(c.id(), c.type(), c.name(), c.arguments()))
                            .toList())
                    .media(fromWireMedia(message.media()))
                    .build();
            case "tool" -> ToolResponseMessage.builder()
                    .results(message.toolResponses().stream().map(WireMapping::fromWire).toList())
                    .metadata(metadata)
                    .build();
            default -> UserMessage.builder().text(text(message)).media(fromWireMedia(message.media()))
                    .metadata(metadata).build();
        };
    }

    /** Maps a list of messages to the wire. */
    public static List<WireMessage> toWire(List<Message> messages) {
        return messages.stream().map(WireMapping::toWire).toList();
    }

    /** Maps a list of wire messages back. */
    public static List<Message> fromWire(List<WireMessage> messages) {
        return messages.stream().map(WireMapping::fromWire).toList();
    }

    // ---------------------------------------------------------------- options and tools

    /** Maps the portable part of chat options to the wire; null options map to null. */
    public static WireOptions toWire(ChatOptions options) {
        if (options == null) {
            return null;
        }
        return new WireOptions(options.getModel(), options.getTemperature(), options.getMaxTokens(),
                options.getTopP(), options.getTopK(), options.getFrequencyPenalty(),
                options.getPresencePenalty(), options.getStopSequences(),
                ProviderExtras.encode(ProviderExtras.read(options)));
    }

    /** The tool definitions a prompt's options carry. */
    public static List<WireToolDefinition> toolDefinitions(ChatOptions options) {
        if (options instanceof ToolCallingChatOptions tools && tools.getToolCallbacks() != null) {
            return tools.getToolCallbacks().stream()
                    .map(ToolCallback::getToolDefinition)
                    .map(d -> new WireToolDefinition(d.name(), d.description(), d.inputSchema()))
                    .toList();
        }
        return List.of();
    }

    /**
     * Rebuilds chat options on the server: the portable values, the model to
     * call, and definition-only tool callbacks. The request's provider extras
     * are not applied here: the server applies the ones its policy accepts
     * through {@link #forProvider(ChatOptions, ToolCallingChatOptions, Map)}.
     *
     * @param options the wire options, or null
     * @param model   the model to call
     * @param tools   the tool definitions
     * @return the options
     */
    public static ToolCallingChatOptions fromWire(WireOptions options, String model,
                                                  List<WireToolDefinition> tools) {
        ToolCallingChatOptions.Builder<?> builder = ToolCallingChatOptions.builder().model(model);
        if (options != null) {
            builder.temperature(options.temperature()).maxTokens(options.maxTokens())
                    .topP(options.topP()).topK(options.topK())
                    .frequencyPenalty(options.frequencyPenalty())
                    .presencePenalty(options.presencePenalty());
            if (options.stopSequences() != null) {
                builder.stopSequences(options.stopSequences());
            }
        }
        if (!tools.isEmpty()) {
            builder.toolCallbacks(tools.stream().<ToolCallback>map(DefinitionOnlyToolCallback::new).toList());
        }
        return builder.build();
    }

    /**
     * The request's options in the provider's own options type. In Spring AI 2.0 a provider model such as
     * {@code OpenAiChatModel} reads only its own options class, so the server lays the request's options over the
     * provider's defaults, as a {@code ChatClient} does. A model whose defaults carry no tools (a plain
     * {@code ChatModel}) keeps the request's options as they are, so its tool definitions survive.
     *
     * @param defaults the provider model's default options
     * @param request  the options rebuilt from the wire
     * @return the options to call the provider with
     */
    public static ChatOptions forProvider(ChatOptions defaults, ToolCallingChatOptions request) {
        return forProvider(defaults, request, Map.of());
    }

    /**
     * The request's options in the provider's own options type, with provider extras: set through the provider's
     * extra body over the one its defaults carry (srad/agentspaces-springai-agent.md SAA-P-02). A model whose
     * options are Spring AI's generic ones gets {@link FleetChatOptions} carrying them.
     *
     * @param defaults the provider model's default options
     * @param request  the options rebuilt from the wire
     * @param extras   the accepted extras, decoded
     * @return the options to call the provider with
     * @throws FleetModelException when there are extras and the provider's options take none
     */
    public static ChatOptions forProvider(ChatOptions defaults, ToolCallingChatOptions request,
                                          Map<String, Object> extras) {
        ChatOptions.Builder<?> builder;
        if (defaults != null && defaults.mutate() instanceof ToolCallingChatOptions.Builder<?> own) {
            builder = own.combineWith(request.mutate());
        } else if (extras.isEmpty()) {
            return request;
        } else {
            builder = FleetChatOptions.builder().combineWith(request.mutate());
        }
        if (ProviderExtras.apply(builder, defaults, extras)) {
            return builder.build();
        }
        if (builder.getClass() == org.springframework.ai.model.tool.DefaultToolCallingChatOptions.Builder.class) {
            // generic options, not a provider's: a custom ChatModel reads the extras from FleetChatOptions
            return FleetChatOptions.builder().combineWith(builder).extra(extras).build();
        }
        throw new FleetModelException("provider options " + builder.getClass().getName()
                + " take no extras; cannot apply " + new java.util.TreeSet<>(extras.keySet()));
    }

    /** A tool known by its definition only: the caller runs it, never the server. */
    public record DefinitionOnlyToolCallback(WireToolDefinition wire) implements ToolCallback {
        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder().name(wire.name()).description(wire.description())
                    .inputSchema(wire.inputSchema()).build();
        }

        @Override
        public String call(String toolInput) {
            throw new UnsupportedOperationException("tool '" + wire.name()
                    + "' runs on the caller; a model server never executes tools");
        }
    }

    // ---------------------------------------------------------------- responses

    /** Maps a response's generations to the wire. */
    public static List<WireGeneration> generations(ChatResponse response) {
        List<WireGeneration> generations = new ArrayList<>();
        for (Generation generation : response.getResults()) {
            String finish = generation.getMetadata() == null ? null : generation.getMetadata().getFinishReason();
            generations.add(new WireGeneration(toWire(generation.getOutput()), finish));
        }
        return generations;
    }

    /** Maps a response's usage to the wire, or null when it reports none. */
    public static WireUsage usage(ChatResponse response) {
        if (response.getMetadata() == null || response.getMetadata().getUsage() == null) {
            return null;
        }
        Usage usage = response.getMetadata().getUsage();
        return new WireUsage(usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens());
    }

    /**
     * Rebuilds a response on the caller.
     *
     * @param generations the generations
     * @param usage       the usage, or null
     * @param model       the model that answered
     * @param id          the response id
     * @return the response
     */
    public static ChatResponse toResponse(List<WireGeneration> generations, WireUsage usage,
                                          String model, String id) {
        return toResponse(generations, usage, model, id, Map.of());
    }

    /**
     * Rebuilds a response on the caller, with extra metadata.
     *
     * @param generations the generations
     * @param usage       the usage, or null
     * @param model       the model that answered
     * @param id          the response id
     * @param extra       extra metadata, for example the serving peer and attempt
     * @return the response
     */
    public static ChatResponse toResponse(List<WireGeneration> generations, WireUsage usage,
                                          String model, String id, Map<String, Object> extra) {
        List<Generation> results = new ArrayList<>();
        for (WireGeneration generation : generations) {
            AssistantMessage output = generation.output() == null ? new AssistantMessage("")
                    : (AssistantMessage) fromWire(assistant(generation.output()));
            results.add(generation.finishReason() == null ? new Generation(output)
                    : new Generation(output, ChatGenerationMetadata.builder()
                            .finishReason(generation.finishReason()).build()));
        }
        ChatResponseMetadata.Builder metadata = ChatResponseMetadata.builder().id(id);
        extra.forEach(metadata::keyValue);
        if (model != null) {
            metadata.model(model);
        }
        if (usage != null) {
            metadata.usage(new DefaultUsage(usage.promptTokens(), usage.completionTokens(),
                    usage.totalTokens()));
        }
        return new ChatResponse(results, metadata.build());
    }

    // ---------------------------------------------------------------- internals

    private static WireMessage assistant(WireMessage message) {
        return "assistant".equals(message.role()) ? message
                : new WireMessage("assistant", message.text(), message.toolCalls(), List.of(),
                        message.media(), message.metadata(), message.parts());
    }

    private static String text(WireMessage message) {
        return message.text() == null ? "" : message.text();
    }

    /** The message's parts for the wire, or none when the flat fields carry it whole. */
    static List<WirePart> parts(Message message) {
        if (message instanceof AbstractMessage withParts && !flat(withParts.getParts())) {
            return withParts.getParts().stream().map(WireMapping::toWire).toList();
        }
        return List.of();
    }

    /** Whether the flat fields rebuild these parts exactly: legacy order, plain parts, one text part at most. */
    private static boolean flat(List<MessagePart> parts) {
        int phase = 0; // 0 text, 1 tool calls, 2 media
        boolean text = false;
        for (MessagePart part : parts) {
            if (part.payload() != null || !part.attributes().isEmpty()) {
                return false;
            }
            switch (part) {
                case TextPart ignored -> {
                    if (phase > 0 || text) {
                        return false;
                    }
                    text = true;
                }
                case ToolCallPart ignored -> {
                    if (phase > 1) {
                        return false;
                    }
                    phase = 1;
                }
                case MediaPart ignored -> phase = 2;
                case ToolResultPart ignored -> {
                    // its error flag and content travel on WireToolResponse
                }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }

    /** Maps one part to the wire. */
    static WirePart toWire(MessagePart part) {
        WirePayload payload = part.payload() == null ? null
                : new WirePayload(part.payload().provider(), part.payload().kind(), part.payload().data());
        Map<String, String> attributes = part.attributes();
        return switch (part) {
            case TextPart text -> new WirePart(WirePart.TEXT, text.text(), null, null, null, null, payload,
                    attributes, null, null);
            case ReasoningPart reasoning -> new WirePart(WirePart.REASONING, reasoning.text(), reasoning.summary(),
                    null, null, null, payload, attributes, null, null);
            case ToolCallPart call -> new WirePart(WirePart.TOOL_CALL, null, null, toWire(call.toolCall()), null,
                    null, payload, attributes, null, null);
            case ToolResultPart result -> new WirePart(WirePart.TOOL_RESULT, null, null, null, toWire(result),
                    null, payload, attributes, null, null);
            case MediaPart media -> new WirePart(WirePart.MEDIA, null, null, null, null,
                    media(List.of(media.media())).get(0), payload, attributes, null, null);
            case UnknownPart unknown -> new WirePart(WirePart.UNKNOWN, unknown.rawJson(), null, null, null, null,
                    payload, attributes, unknown.provider(), unknown.kind());
            default -> new WirePart(WirePart.UNKNOWN, String.valueOf(part), null, null, null, null, payload,
                    attributes, UnknownPart.SPRING_AI_PROVIDER, part.getClass().getSimpleName());
        };
    }

    /**
     * Maps one wire part back. A kind this reader does not know, or a part missing the record its kind needs, comes
     * back as an {@link UnknownPart}, so the message keeps it in place.
     */
    static MessagePart fromWire(WirePart part) {
        OpaquePayload payload = part.payload() == null ? null
                : new OpaquePayload(part.payload().provider(), part.payload().kind(), part.payload().data());
        Map<String, String> attributes = part.attributes();
        if (WirePart.TEXT.equals(part.kind())) {
            return new TextPart(part.text(), payload, attributes);
        }
        if (WirePart.REASONING.equals(part.kind())) {
            return new ReasoningPart(blankToNull(part.text()), blankToNull(part.summary()), payload, attributes);
        }
        if (WirePart.TOOL_CALL.equals(part.kind()) && part.toolCall() != null) {
            return new ToolCallPart(fromWire(part.toolCall()), payload, attributes);
        }
        if (WirePart.TOOL_RESULT.equals(part.kind()) && part.toolResult() != null) {
            ToolResultPart result = fromWire(part.toolResult());
            return new ToolResultPart(result.id(), result.name(), result.content(), result.isError(), payload,
                    attributes);
        }
        if (WirePart.MEDIA.equals(part.kind()) && part.media() != null) {
            return new MediaPart(fromWireMedia(List.of(part.media())).get(0), payload, attributes);
        }
        return new UnknownPart(part.origin().isBlank() ? UnknownPart.SPRING_AI_PROVIDER : part.origin(),
                part.originKind().isBlank() ? part.kind() : part.originKind(), part.text(), payload, attributes);
    }

    private static WireToolCall toWire(AssistantMessage.ToolCall call) {
        return new WireToolCall(call.id(), call.type(), call.name(), call.arguments());
    }

    private static AssistantMessage.ToolCall fromWire(WireToolCall call) {
        return new AssistantMessage.ToolCall(call.id(), call.type(), call.name(), call.arguments());
    }

    /** A tool result: its text in {@code responseData}, and its content only when that text would lose some. */
    private static WireToolResponse toWire(ToolResultPart result) {
        List<MessagePart> content = result.content();
        boolean plain = content.isEmpty() || (content.size() == 1 && content.get(0) instanceof TextPart text
                && text.payload() == null && text.attributes().isEmpty());
        return new WireToolResponse(result.id(), result.name(), result.toToolResponse().responseData(),
                result.isError(), plain ? List.of() : content.stream().map(WireMapping::toWire).toList());
    }

    private static ToolResultPart fromWire(WireToolResponse response) {
        List<MessagePart> content = !response.content().isEmpty()
                ? response.content().stream().map(WireMapping::fromWire).toList()
                : response.responseData() == null ? List.of() : List.of(TextPart.of(response.responseData()));
        return new ToolResultPart(response.id(), response.name(), content, response.isError(), null, Map.of());
    }

    private static String blankToNull(String text) {
        return text == null || text.isEmpty() ? null : text;
    }

    private static Map<String, String> stringMetadata(Map<String, Object> metadata) {
        Map<String, String> out = new LinkedHashMap<>();
        if (metadata != null) {
            metadata.forEach((key, value) -> {
                if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                    out.put(key, String.valueOf(value));
                }
            });
        }
        return out;
    }

    private static List<WireMedia> media(List<Media> media) {
        if (media == null || media.isEmpty()) {
            return List.of();
        }
        List<WireMedia> out = new ArrayList<>();
        for (Media item : media) {
            Object data = item.getData();
            String mime = item.getMimeType() == null ? null : item.getMimeType().toString();
            if (data instanceof byte[] bytes) {
                out.add(new WireMedia(mime, item.getName(), bytes, null));
            } else if (data instanceof URI || data instanceof URL) {
                out.add(new WireMedia(mime, item.getName(), null, data.toString()));
            } else if (data instanceof String text && (text.startsWith("http:") || text.startsWith("https:"))) {
                out.add(new WireMedia(mime, item.getName(), null, text));
            } else {
                out.add(new WireMedia(mime, item.getName(), item.getDataAsByteArray(), null));
            }
        }
        return out;
    }

    private static List<Media> fromWireMedia(List<WireMedia> media) {
        List<Media> out = new ArrayList<>();
        for (WireMedia item : media) {
            Media.Builder builder = Media.builder().mimeType(MimeType.valueOf(item.mimeType()));
            if (item.name() != null) {
                builder.name(item.name());
            }
            if (item.data() != null) {
                builder.data(item.data());
            } else {
                builder.data(URI.create(item.url()));
            }
            out.add(builder.build());
        }
        return out;
    }
}
