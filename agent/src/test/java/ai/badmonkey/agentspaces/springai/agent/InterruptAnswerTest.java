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

import ai.badmonkey.agentspaces.connect.hitl.Hitl;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * From a desk's decision to a resume value, by the table of srad/agentspaces-springai-agent.md §3.5 (SAA-H-06), and
 * the check every answer passes against the interrupt's resume type (SAA-H-03).
 */
class InterruptAnswerTest {

    public record Option(String trip, String carrier) {
    }

    private static AgentInterrupt interrupt(String shape, String answerType, String payloadJson, String onReject) {
        return new AgentInterrupt("desk:e1", "desk", "s", "desk/approve", "q", payloadJson, answerType, shape,
                "aspace://g/asset/p/approvals", "p", "inv-1", AgentInterrupt.WAITING, onReject, Map.of(),
                Instant.now());
    }

    private static Hitl.Decision decision(String verdict, String amended) {
        return new Hitl.Decision("inv-1", verdict, List.of("person:ana"), "", "", "too dear", "", amended,
                Instant.now(), null, null);
    }

    @Test
    void anApprovalResumesWithTheProposalOrTheDesksAmendedValue() {
        AgentInterrupt same = interrupt("same", Option.class.getName(), "{\"trip\":\"T1\",\"carrier\":\"partner\"}",
                "fail");
        assertThat(InterruptBridge.answer(same, decision(Hitl.APPROVED, "")).valueJson())
                .isEqualTo(same.payloadJson());
        assertThat(InterruptBridge.answer(same, decision(Hitl.AMENDED, "{\"trip\":\"T1\",\"carrier\":\"own\"}"))
                .valueJson()).contains("own");
        InterruptBridge.Answer bad = InterruptBridge.answer(same, decision(Hitl.AMENDED, "{\"seats\":2}"));
        assertThat(bad.failure()).contains("does not decode");
        assertThat(bad.keepWaiting()).isTrue();
    }

    @Test
    void aValueTheRunNeedsMustComeWithTheApproval() {
        AgentInterrupt value = interrupt("value", Option.class.getName(), "\"Which carrier?\"", "fail");
        InterruptBridge.Answer bare = InterruptBridge.answer(value, decision(Hitl.APPROVED, ""));
        assertThat(bare.keepWaiting()).isTrue();
        assertThat(bare.failure()).contains(Option.class.getName());
        assertThat(InterruptBridge.answer(value, decision(Hitl.AMENDED, "{\"trip\":\"T1\",\"carrier\":\"own\"}"))
                .valueJson()).contains("own");
    }

    @Test
    void aRejectionEndsTheRunUnlessAYesOrNoQuestionResumesWithFalse() {
        assertThat(InterruptBridge.answer(interrupt("same", Option.class.getName(), "{}", "fail"),
                decision(Hitl.REJECTED, "")).failure()).isEqualTo("rejected by person:ana: too dear");
        assertThat(InterruptBridge.answer(interrupt("boolean", Boolean.class.getName(), "\"q\"", "fail"),
                decision(Hitl.REJECTED, "")).failure()).startsWith("rejected");
        assertThat(InterruptBridge.answer(interrupt("boolean", Boolean.class.getName(), "\"q\"", "resume"),
                decision(Hitl.REJECTED, "")).valueJson()).isEqualTo("false");
        assertThat(InterruptBridge.answer(interrupt("boolean", Boolean.class.getName(), "\"q\"", "fail"),
                decision(Hitl.APPROVED, "")).valueJson()).isEqualTo("true");
        assertThat(InterruptBridge.answer(interrupt("decision", Hitl.Decision.class.getName(), "\"q\"", "fail"),
                decision(Hitl.REJECTED, "")).valueJson()).contains("\"verdict\":\"rejected\"");
    }

    @Test
    void anExpiredOrRefusedAskEndsTheRun() {
        AgentInterrupt same = interrupt("same", Option.class.getName(), "{}", "resume");
        assertThat(InterruptBridge.answer(same, decision(Hitl.EXPIRED, "")).failure()).contains("expired");
        assertThat(InterruptBridge.answer(same, new Hitl.Decision("inv-1", "refused", List.of(), "", "", "",
                "", "", null, null, "not-a-decider")).failure()).contains("refused");
    }

    @Test
    void everyAnswerIsCheckedAgainstTheResumeType() {
        AgentInterrupt same = interrupt("same", Option.class.getName(), "{}", "fail");
        ClassLoader loader = getClass().getClassLoader();
        assertThat(InterruptBridge.decode(same, "{\"trip\":\"T1\",\"carrier\":\"own\"}", loader))
                .isEqualTo(new Option("T1", "own"));
        for (String wrong : List.of("{\"airline\":42}", "{}", "{\"trip\":\"T1\"}", "null", "[1]")) {
            assertThatThrownBy(() -> InterruptBridge.decode(same, wrong, loader)).as(wrong)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(Option.class.getName());
        }
        assertThat(InterruptBridge.decode(interrupt("value", "", "\"q\"", "fail"), "{\"any\":1}", loader))
                .isEqualTo(Map.of("any", 1));
    }
}
