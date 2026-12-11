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
package ai.badmonkey.agentspaces.springai.autoconfigure;

import ai.badmonkey.agentspaces.springai.guardrail.FleetGuardrails;
import ai.badmonkey.agentspaces.springai.guardrail.GuardrailAdvisor;
import org.springframework.ai.chat.client.ChatClientBuilderCustomizer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.time.InstantSource;
import java.util.List;

/**
 * Guardrails for Spring AI when {@code agentspaces.springai.guardrails.enabled=true}
 * (srad/springai-callback-updates.md SCU-S-02, S-07): one {@link FleetGuardrails} screener, the {@link GuardrailAdvisor}
 * over it, and (unless {@code advisor=false}) a customizer that puts the advisor on every auto-configured
 * {@code ChatClient}. Spring AI Agent's feature and screen node use the same screener.
 */
@AutoConfiguration
@ConditionalOnClass(name = "ai.badmonkey.agentspaces.guardrail.Guardrails")
@ConditionalOnProperty(prefix = "agentspaces.springai.guardrails", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(FleetGuardrailProperties.class)
public class FleetGuardrailAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public FleetGuardrails fleetGuardrails(FleetGuardrailProperties properties) {
        return new FleetGuardrails(FleetGuardrails.policy(properties.checks(), properties.onError()), List.of(),
                properties.timeout(), InstantSource.system());
    }

    @Bean
    @ConditionalOnMissingBean
    public GuardrailAdvisor guardrailAdvisor(FleetGuardrails guardrails, FleetGuardrailProperties properties) {
        return new GuardrailAdvisor(guardrails, properties.screenToolResults(), properties.screenReplies());
    }

    @Bean
    @ConditionalOnProperty(prefix = "agentspaces.springai.guardrails", name = "advisor", havingValue = "true",
            matchIfMissing = true)
    public ChatClientBuilderCustomizer guardrailChatClientCustomizer(GuardrailAdvisor advisor) {
        return builder -> builder.defaultAdvisors(advisor);
    }
}
