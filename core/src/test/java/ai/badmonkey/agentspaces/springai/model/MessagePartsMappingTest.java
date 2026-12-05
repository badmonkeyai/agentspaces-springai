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

import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.springai.model.wire.ModelRequest;
import ai.badmonkey.agentspaces.springai.model.wire.WireMessage;
import ai.badmonkey.agentspaces.springai.model.wire.WirePart;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeTypeUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring AI 2.1's message parts on the wire (srad/agentspaces-springai-agent.md SAA-M-10): what the flat fields
 * cannot carry travels in {@code parts}, a plain message is written exactly as before, and a reader without parts
 * still sees the flat view.
 */
class MessagePartsMappingTest {

    private static final CborCodec CODEC = CborCodec.defaultCodec();
    private static final OpaquePayload SIGNATURE = new OpaquePayload("anthropic", "signature", "sig-1");
    private static final AssistantMessage.ToolCall CALL =
            new AssistantMessage.ToolCall("c1", "function", "lookup", "{\"q\":\"a\"}");

    @Test
    void aPlainMessageCarriesNoParts() {
        List<Message> plain = List.of(new UserMessage("hi"),
                AssistantMessage.builder().content("calling").toolCalls(List.of(CALL)).build(),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse("c1", "lookup", "{\"hit\":true}"))).build());

        for (WireMessage wire : WireMapping.toWire(plain)) {
            assertThat(wire.parts()).as(wire.role()).isEmpty();
        }
        assertThat(WireMapping.toWire(plain.get(2)).toolResponses().get(0).content()).isEmpty();
    }

    @Test
    void reasoningWithItsSignatureSurvivesTheWireInPlace() {
        AssistantMessage message = AssistantMessage.builder()
                .part(new ReasoningPart("think first", "summary", SIGNATURE, Map.of("provider", "anthropic")))
                .part(TextPart.of("the answer"))
                .part(new ToolCallPart(CALL, new OpaquePayload("gemini", "thought_signature", "ts-9"), Map.of()))
                .build();

        WireMessage wire = WireMapping.toWire(message);
        assertThat(wire.text()).as("flat view for readers without parts").isEqualTo("the answer");
        assertThat(wire.toolCalls()).hasSize(1);
        assertThat(wire.parts()).extracting(WirePart::kind)
                .containsExactly(WirePart.REASONING, WirePart.TEXT, WirePart.TOOL_CALL);

        AssistantMessage back = (AssistantMessage) WireMapping.fromWire(CODEC.fromBytes(CODEC.toBytes(wire),
                WireMessage.class));
        assertThat(back.getParts()).isEqualTo(message.getParts());
        assertThat(back.getReasoning().get(0).payload()).isEqualTo(SIGNATURE);
        assertThat(back.getReasoning().get(0).replayableTo("anthropic")).isTrue();
    }

    @Test
    void aResponseWithReasoningComesBackWhole() {
        AssistantMessage output = AssistantMessage.builder()
                .reasoning(new ReasoningPart(null, null, new OpaquePayload("openai", "encrypted_content", "blob"),
                        Map.of()))
                .content("done").build();

        ChatResponse back = WireMapping.toResponse(WireMapping.generations(
                new ChatResponse(List.of(new Generation(output)))), null, "m", "r");

        AssistantMessage message = back.getResult().getOutput();
        assertThat(message.getText()).isEqualTo("done");
        assertThat(message.getReasoning()).singleElement()
                .satisfies(r -> assertThat(r.text()).isNull())
                .satisfies(r -> assertThat(r.payload().data()).isEqualTo("blob"));
    }

    @Test
    void aToolResultKeepsItsErrorFlagAndMediaContent() {
        Media chart = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new byte[] {9, 8}).name("chart").build();
        ToolResponseMessage tool = ToolResponseMessage.builder()
                .result(new ToolResultPart("c1", "plot", List.of(TextPart.of("see chart"), MediaPart.of(chart)),
                        false, null, Map.of()))
                .result(new ToolResultPart("c2", "fetch", List.of(TextPart.of("timeout")), true, null, Map.of()))
                .build();

        WireMessage wire = WireMapping.toWire(tool);
        assertThat(wire.parts()).as("results alone stay flat").isEmpty();
        assertThat(wire.toolResponses().get(0).responseData()).isEqualTo("see chart");
        assertThat(wire.toolResponses().get(0).content()).hasSize(2);
        assertThat(wire.toolResponses().get(1).isError()).isTrue();
        assertThat(wire.toolResponses().get(1).content()).as("plain text needs no content").isEmpty();

        ToolResponseMessage back = (ToolResponseMessage) WireMapping.fromWire(
                CODEC.fromBytes(CODEC.toBytes(wire), WireMessage.class));
        assertThat(back.getResults().get(0).content()).hasSize(2);
        assertThat(((MediaPart) back.getResults().get(0).content().get(1)).media().getDataAsByteArray())
                .containsExactly(9, 8);
        assertThat(back.getResults().get(1).isError()).isTrue();
        assertThat(back.getResponses().get(1).responseData()).isEqualTo("timeout");
    }

    @Test
    void anUnknownPartAndAKindFromANewerWriterAreKeptAsUnknownParts() {
        AssistantMessage message = AssistantMessage.builder()
                .part(new UnknownPart("openai", "web_search_call", "{\"id\":\"ws_1\"}", null, Map.of()))
                .content("found it").build();

        WireMessage wire = WireMapping.toWire(message);
        AssistantMessage back = (AssistantMessage) WireMapping.fromWire(wire);
        assertThat(back.getParts()).isEqualTo(message.getParts());

        WireMessage newer = new WireMessage("assistant", "x", List.of(), List.of(), List.of(), Map.of(),
                List.of(new WirePart("citation", "{\"url\":\"u\"}", null, null, null, null, null, Map.of(), null,
                        null), new WirePart(WirePart.TEXT, "x", null, null, null, null, null, Map.of(), null, null)));
        AssistantMessage read = (AssistantMessage) WireMapping.fromWire(newer);
        assertThat(read.getParts().get(0)).isInstanceOfSatisfying(UnknownPart.class,
                u -> assertThat(u.kind()).isEqualTo("citation"));
        assertThat(read.getText()).isEqualTo("x");
    }

    @Test
    void streamingPartsKeepTheirIndexAndPartialFlag() {
        AssistantMessage delta = AssistantMessage.builder()
                .part(StreamingParts.partial(ReasoningPart.of("thin"), 0)).build();

        WireMessage wire = WireMapping.toWire(delta);
        MessagePart back = ((AssistantMessage) WireMapping.fromWire(wire)).getParts().get(0);
        assertThat(StreamingParts.partIndex(back)).isZero();
        assertThat(StreamingParts.isPartial(back)).isTrue();
    }

    @Test
    void aRequestWithPartsRoundTripsThroughTheCodec() {
        List<Message> history = List.of(new UserMessage("q"), AssistantMessage.builder()
                .reasoning(new ReasoningPart("r", null, SIGNATURE, Map.of())).content("a").build());
        ModelRequest request = new ModelRequest("r1", "m", WireMapping.toWire(history), null, List.of(), false, "");

        ModelRequest decoded = CODEC.fromBytes(CODEC.toBytes(request), ModelRequest.class);
        assertThat(WireMapping.fromWire(decoded.messages())).isEqualTo(history);
    }
}
