# Example: the Spring AI Agent disruption desk

The disruption desk from Spring AI Agent's announcement, on a fleet. A traveller's message goes through four steps in
a `GraphAgent`:

1. **triage**: a Spring AI chat call turns the message into a `Disruption`;
2. **options**: our own flights and the `rail` action of another peer, in parallel; the cheaper option wins;
3. **compliance**: the run stops until a duty manager at the `approvals` desk approves;
4. **book**: the approved option becomes a `Rebooking`.

The desk is served from configuration on every replica, so any replica can take a traveller's message. A replica that
dies mid-run leaves its checkpoint, and the next replica continues after the last completed step. Everything runs
offline on a scripted model.

## What it demonstrates

- **A fleet agent in a graph.** `fleet.agent("rail", Disruption.class, Option.class)` is a parallel branch whose work
  is done by whichever peer serves `rail`: a Python peer in the test, a Java stand-in in the demo.
- **Served agents.** `agentspaces.springai.agent.serve[0]` serves the `disruptionDesk` bean as the `disruption-desk`
  action on each replica.
- **Crash and resume.** In the test, replica A dies after the options step; replica B continues without triaging
  again or asking the rail peer twice. The time from the kill to the resumed run is recorded in the measurements
  store (`springai-agent.desk.resume`).
- **A desk of people.** The run stops at `compliance` and asks the `approvals` desk. Only the desk's decision resumes
  it, so the caller's fleet agent simply waits for the `Rebooking`.
- **Any language calls it.** The Python peer calls `disruption-desk` like any card action, with no Spring AI Agent
  knowledge.

## The pieces

| File | What it is |
|---|---|
| `DeskFleet.java` | The records, the desk graph, the Boot applications (replica, approvals desk, caller, Java rail stand-in) and their properties |
| `ApprovalsDesk.java` | A scripted desk of people: an `approvals` desk card and the duty manager's decisions |
| `DemoChatModel.java` | The scripted model triage asks |
| `python/rail_peer.py` | The Python peer: serves `rail`, and calls the desk on request |
| `DeskFleetTest.java` | The acceptance test: the scenarios above, in order, with the Python peer |
| `DeskRoles.java`, `compose.yaml`, `docker/` | One role per container, and the Docker Compose file |

## Run it

```bash
# the test: four Java peers and the Python peer in one run (needs the Python client at $PYTHON)
mvn -q -Pexamples -pl examples/springai-agent-desk test

# the demo: Java only, with the rail stand-in
mvn -q -Pexamples -pl examples/springai-agent-desk compile exec:java
```

## Run it in containers

`compose.yaml` runs each role in its own container: the approvals desk, two replicas, the Python rail peer and a
caller that sends three travellers' messages and exits.

```bash
./docker/prepare.sh                                   # builds the jar and copies the Python client
docker compose up --build --exit-code-from caller     # passes when all three are rebooked
```

- Every peer listens on `0.0.0.0` and advertises its service name (`agentspaces.advertise`), so peers in other
  containers can dial it.
- The approvals desk writes its card id to a shared volume, and the replicas read it there.
- To watch a replica die mid-run, start everything but the caller, run the caller, and kill a replica while a run
  is in its options step: `docker compose up -d --build approvals replica-a replica-b rail`, then
  `docker compose run --rm caller`, then `docker compose kill replica-a`.

The images copy the jars from your build, so install `agentspaces-springai` first.

The guide's "Spring AI Agent on a fleet" section, and `docs/agents.md` in this repository, explain each piece.
