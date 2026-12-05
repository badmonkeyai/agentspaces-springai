# Spring AI Agent on a fleet

Written for: Spring AI developers who build agents with Spring AI Agent and want them on a fleet.

`agentspaces-springai-agent` runs Spring AI Agent's agents (`Agent<I, O>`, `GraphAgent`, checkpoints, interrupts) on an AgentSpaces fleet. It is experimental while Spring AI Agent (0.8.x) incubates. The module is inert unless Spring AI Agent is on the classpath, or with `agentspaces.springai.agent.enabled=false`.

```xml
<dependency>
  <groupId>ai.badmonkey.agentspaces</groupId>
  <artifactId>agentspaces-springai-agent</artifactId>
</dependency>
```

## Call the fleet from a graph

`FleetAgents` (a bean with the starter) turns a card action into an `Agent`. Place it as a sub-agent, a parallel branch or a tool. The action is looked up on the live cards at each call.

```java
Agent<Disruption, Option> rail = fleet.agent("rail", Disruption.class, Option.class);
Node<Disruption, List<Option>> options = AgentNodes.parallel("options",
        List.of(flights, AgentNodes.subAgent("rail", rail)), SelectionPolicy.all());
```

- A call writes the input entry and waits for the result that answers it, up to `fleet-agent.timeout` (5 minutes).
- A worker that crashes needs nothing from you: its entry reappears for another worker.
- On a timeout or a cancel, an input no worker has claimed is taken back.
- `fleet.agent(..).inSession(id)` makes each call part of one conversation.

## Serve an agent on every replica

Declare the agent as a bean and list it under `serve`:

```yaml
agentspaces:
  springai:
    agent:
      serve:
        - name: disruption-desk        # the card action callers name
          bean: disruptionDesk         # an Agent bean
          input: com.acme.TravelerMessage
          output: com.acme.Rebooking
          space: desk
          lease: 1m                    # how soon another replica takes over a dead one
          version: 1.2.0
          interrupt:
            desk: "#approvals"
```

- Each replica takes calls with a lease that it renews while the run makes progress.
- Each completed step writes a checkpoint into the `checkpoints` space. When a replica dies, the next replica continues after the last completed step.
- A newer build continues an older run when its `version` is within the run's range (`compatible-from`, by default the same major version) and the step it resumes still exists. A build that cannot continue lets the call pass to one that can; after five such lapses the run ends with `AgentFailed`.
- Outside the `dev-local` profile, checkpoints need the group's content key (or `checkpoint.allow-plaintext=true`).
- With session memory on (`agentspaces.springai.memory.enabled`), a call tagged with a session gets the whole conversation on whichever replica takes it.

Without Boot, `new FleetAgentServer(group).serve(agent, AgentServing.of("disruption-desk", In.class, Out.class))` does the same.

## Stop for an answer

A step made with `AgentNodes.interrupt` stops the run until someone answers. The replica keeps the checkpoint and tells the caller the run is waiting (`AgentInterrupted`).

| `interrupt.answer-from` | Who answers | What the caller sees |
|---|---|---|
| `caller` (default without a desk) | the caller | a fleet caller's run is interrupted in turn; resuming it sends the answer. A2A: `input-required` |
| `desk` (default with a desk) | only the desk's issuer | the call keeps waiting. A2A: `working`, "waiting for approval" |
| `either` | both; the first answer wins | as `caller` |

- A desk's approval resumes with the proposed value, or the desk's corrected value.
- A yes-or-no interrupt resumes with `true`, or with `false` under `interrupt.on-reject=resume`. Any other rejection ends the run with `AgentFailed`.
- An answer must match the interrupt's resume type field for field; a wrong answer is refused and the run keeps waiting.
- Ask after the first step. A checkpoint is saved when a step completes, so a question in a run's very first step has nothing to resume from, and the run ends with `AgentFailed` saying so.
- A waiting run is kept as long as the desk's question (`interrupt.within`, capped by the desk), or `checkpoint.interrupted-lease` (7 days) without a desk.

## Reach a served agent over A2A

With the AgentSpaces A2A gateway on, every served agent is an A2A skill, over JSON-RPC and HTTP+JSON at the same URL.

- A partner sends the input record as a data part, or a text part when the record has one `String` field. It gets the output record back as one part: text for a one-`String` record, data otherwise.
- The partner's `contextId` is the run's session.
- `input-required`, `working` while a desk decides, and cancel follow the table above. Only the task's own caller can see, answer or cancel it.
- A Spring AI Agent partner reads a data part with an output converter:

```java
Agent<Disruption, Option> desk = A2ARemoteAgent.builder(card).inputType(Disruption.class)
        .outputConverter(Option.class, (artifacts, ctx) ->
                json.convertValue(((DataPart) artifacts.get(0).parts().get(0)).data(), Option.class))
        .build();
```

- A partner outside the fleet can be a branch beside fleet agents in the same graph. A partner that answers with a message and no artifact gives the converter an empty list; the answer is the last agent message in the run's conversation:

```java
static String textOf(List<Artifact> artifacts, ExecutionContext ctx) {
    if (!artifacts.isEmpty()) {
        return ((TextPart) artifacts.get(0).parts().get(0)).text();
    }
    return ctx.getConversation().getMessages().stream().filter(AssistantMessage.class::isInstance)
            .reduce((first, last) -> last).map(Message::getText).orElseThrow();
}
```

## Properties

All keys sit under `agentspaces.springai.agent`.

| Key | Default | What it does |
|---|---|---|
| `enabled` | `true` | Turns the module off. |
| `fleet-agent.timeout` | `5m` | How long a fleet call waits. |
| `serve[].name`, `.bean`, `.input`, `.output`, `.space`, `.lease`, `.concurrency`, `.session`, `.max-attempts` | none; `1m`, `1`, `entry`, `3` | One served agent. |
| `serve[].version`, `.compatible-from`, `.checkpoint` | `0.0.0`, same major, `true` | Which checkpoints this build continues. |
| `serve[].interrupt.desk`, `.on-reject`, `.within`, `.answer-from` | none, `fail`, the desk's, by desk | Who answers an interrupt. |
| `checkpoint.space`, `.lease`, `.interrupted-lease`, `.max-bytes`, `.incompatible-attempts`, `.allow-plaintext` | `checkpoints`, `1h`, `7d`, `64MB`, `5`, `false` | The checkpoint store. |
| `checkpoint.load-timeout` | `30s` | How long an answer waits for its run's checkpoint to reach the replica (at most half the serving's lease). |

With a Micrometer `MeterRegistry`, the server's counters are meters under `agentspaces.agent.*`: runs, resumes, lapses, failed answers, and checkpoint writes and bytes.

## The example

`examples/springai-agent-desk` runs the disruption desk offline on a scripted model:

- the desk served on two replicas;
- a Python peer's rail option;
- a replica that dies mid-run while another continues;
- a duty manager's approval;
- the Python peer calling the desk.

Run it with `mvn -q -Pexamples -pl examples/springai-agent-desk test` (the test needs the Python client at `$PYTHON`), or `exec:java` for the Java-only demo.
