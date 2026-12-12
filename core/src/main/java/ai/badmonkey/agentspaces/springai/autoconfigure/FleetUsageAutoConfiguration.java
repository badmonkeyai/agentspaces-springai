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

import ai.badmonkey.agentspaces.springai.FleetContext;
import ai.badmonkey.agentspaces.springai.FleetTaskScheduler;
import ai.badmonkey.agentspaces.springai.usage.FleetUsage;
import ai.badmonkey.agentspaces.springai.usage.FleetUsageObservationHandler;
import ai.badmonkey.agentspaces.springai.usage.FleetUsagePublisher;
import ai.badmonkey.agentspaces.springai.usage.UsagePanel;
import ai.badmonkey.agentspaces.springai.usage.UsageSink;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.time.ZoneOffset;

/**
 * F6: fleet-wide token usage. An {@code ObservationHandler} bean (which Spring
 * Boot adds to the {@code ObservationRegistry}) feeds the {@link UsageSink}; the
 * default sink, {@link FleetUsage}, keeps local counts, republishes one per-peer
 * total per model into the metrics space on an interval (under a lease of three
 * intervals, ten seconds at least), and optionally writes attributed usage
 * entries; and {@link UsagePanel} shows it all in the fleet console. The fleet
 * total sums those per-peer totals; a restarted peer's count begins at zero.
 */
@AutoConfiguration(after = AgentSpacesSpringAiAutoConfiguration.class)
@ConditionalOnClass(ChatModelObservationContext.class)
@ConditionalOnBean(FleetContext.class)
@ConditionalOnProperty(prefix = "agentspaces.springai.usage", name = "enabled", havingValue = "true")
public class FleetUsageAutoConfiguration {

    /**
     * The default sink.
     *
     * @param fleet      the fleet context
     * @param properties the properties
     * @return the sink
     */
    @Bean
    @ConditionalOnMissingBean(UsageSink.class)
    public FleetUsage fleetUsage(FleetContext fleet, AgentSpacesSpringAiProperties properties,
                                 org.springframework.beans.factory.ObjectProvider<java.time.InstantSource> clock) {
        AgentSpacesSpringAiProperties.Usage usage = properties.usage();
        return new FleetUsage(
                usage.metricsSpace().isBlank() ? null
                        : fleet.requiredSpace(usage.metricsSpace(), "agentspaces.springai.usage.metrics-space"),
                usage.entryLease(), usage.publishInterval(), utc(clock));
    }

    /**
     * Feeds Spring AI's model observations to the sink.
     *
     * @param sink  the application's sink, or the default, resolved at the first model call
     * @param fleet the fleet context, resolved at the first model call
     * @return the handler
     */
    @Bean
    @ConditionalOnMissingBean
    public FleetUsageObservationHandler fleetUsageObservationHandler(
            org.springframework.beans.factory.ObjectProvider<UsageSink> sink,
            org.springframework.beans.factory.ObjectProvider<FleetContext> fleet) {
        // resolved at the first model call: the observation registry builds its handlers before the fleet, and the
        // fleet's instrumentation (agentspaces-observability) needs the registry (§10.14)
        return new FleetUsageObservationHandler(sink::getObject, () -> fleet.getObject().peerId().value());
    }

    /**
     * Republishes this peer's running totals into the metrics space on the publish interval.
     *
     * @param usage      the default sink
     * @param scheduler  the scheduler
     * @param properties the properties
     * @return the publisher
     */
    @Bean
    @ConditionalOnBean(FleetUsage.class)
    @ConditionalOnMissingBean
    public FleetUsagePublisher fleetUsagePublisher(FleetUsage usage, FleetTaskScheduler scheduler,
                                                   AgentSpacesSpringAiProperties properties) {
        return new FleetUsagePublisher(usage, scheduler.scheduler(), properties.usage().publishInterval());
    }

    /**
     * The console panel.
     *
     * @param usage the default sink
     * @return the panel
     */
    @Bean
    @ConditionalOnBean(FleetUsage.class)
    @ConditionalOnMissingBean
    public UsagePanel usagePanel(FleetUsage usage) {
        return new UsagePanel(usage);
    }

    /**
     * The context's clock, the starter's one time source (srad/agentspaces-event-loop.md EL-C-06), so usage stamps
     * read the clock the node runs on ({@code VirtualTime} in a test); the system's UTC clock when there is none.
     */
    static Clock utc(org.springframework.beans.factory.ObjectProvider<java.time.InstantSource> clock) {
        java.time.InstantSource source = clock.getIfUnique();
        return source == null ? Clock.systemUTC() : source.withZone(ZoneOffset.UTC);
    }
}
