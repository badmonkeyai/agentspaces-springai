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

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.ad.AssetCard;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.connect.AssetInvocations;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocation;
import ai.badmonkey.agentspaces.connect.AssetInvocations.AssetInvocationResult;
import ai.badmonkey.agentspaces.identity.AdvertisementSigner;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A desk of people, scripted for the demo: an {@code approvals} desk card (shape {@code hitl:approval}) whose asks
 * arrive in the {@code desk} space, answered by a duty manager. In production the desk is a HITL desk agent with its
 * channels; the served agent sees no difference, because only the desk's card and the decisions its issuer writes
 * matter to it.
 */
public final class ApprovalsDesk {

    /** The desk's asset name. */
    public static final String NAME = "approvals";

    private final Space space;
    private final AssetCard card;

    /**
     * Publishes the desk's card.
     *
     * @param group the group the desk answers in
     */
    public ApprovalsDesk(AgentSpaces.GroupContext group) {
        Map<String, String> access = new LinkedHashMap<>();
        access.put("mode", "invoke");
        access.put("invoke", AssetInvocations.CAPABILITY);
        access.put("invoke-ops", "ask,status,cancel,pending,decide");
        access.put("deciders", "role:duty-manager");
        access.put("quorum", "1");
        access.put("decide-within", "PT4H");
        access.put("space", "desk");
        this.card = new AssetCard("aspace://" + group.id().value() + "/asset/" + group.identity().peerId().value()
                + "/" + NAME, group.identity().peerId(), group.id(), Instant.now(), Duration.ofHours(12), NAME,
                "desk://" + NAME, "Duty managers approve rebookings", "hitl:approval", "PT5M", Map.of(), access);
        this.space = group.space("desk");
        group.discovery().publish(new AdvertisementSigner().sign(card, group.identity()));
    }

    /** The desk's card id, which a serving names as its interrupt desk. */
    public String cardId() {
        return card.id();
    }

    /** The next ask, taken so no one else answers it. */
    public Optional<TakenEntry<AssetInvocation>> nextAsk(Duration wait) {
        return space.take(Template.of(AssetInvocation.class).where("asset", Matchers.eq(NAME)),
                Lease.of(Duration.ofMinutes(5)), wait);
    }

    /**
     * Decides an ask, as the desk's issuer.
     *
     * @param ask     the ask
     * @param verdict {@code approved} or {@code rejected}
     * @param by      who decided
     * @param reason  why
     */
    public void decide(TakenEntry<AssetInvocation> ask, String verdict, String by, String reason) {
        space.complete(ask, new AssetInvocationResult(1, ask.entry().invocationId(), NAME, "ask", true,
                Map.of("verdict", verdict, "by", by, "reason", reason,
                        "argsHash", ask.entry().params().getOrDefault("argsHash", ""),
                        "decidedAt", Instant.now().toString()), null), Lease.of(Duration.ofHours(1)));
    }

    /** Approves the next ask, for the demo. */
    public void approveNext(Duration wait, String by) {
        nextAsk(wait).ifPresent(ask -> {
            System.out.println("desk asked: " + ask.entry().params().get("question"));
            decide(ask, "approved", by, "within policy");
        });
    }
}
