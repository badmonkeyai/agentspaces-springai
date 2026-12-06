# Example: every client at one desk

The disruption desk with every AgentSpaces client in one group, and two agent frameworks in one Java process.

- **One Java application** holds a Spring AI Agent graph (the desk) and an Embabel agent (the fare auditor). The test
  runs two replicas of it.
- **Python, Ruby, TypeScript and Rust peers** each serve one branch of the desk's `options` step: rail, bus,
  ferry and coach. Each also calls the desk, as any client calls a card action.
- **A Java fleet agent and Embabel's planner** call the desk too.

Each run goes through these steps:

1. triage on a scripted model;
2. five carriers in parallel (the desk's own flights and the four peers);
3. the cheapest option, the Rust coach;
4. the Embabel agent's `audit` action, over the fleet though it runs in the same process;
5. a duty manager's approval;
6. booking.

## What it shows

- **Spring AI Agent and Embabel in one process.** The desk's graph calls the Embabel agent's `audit` action through a
  fleet agent: Embabel's map-of-1 action is served as an addressed take. Embabel's planner reaches the desk through
  the bridge's generated fleet agent, by the desk card's goal.
- **Every language serves and calls.** Each peer's branch is a plain take in its own space (a plain take claims every
  entry of its type in its space). Each peer's call carries its reply tag and its caller-peer tag.
- **One answer per caller.** Every carrier serves every run exactly once, and every caller gets its own booking.

## The pieces

| File | What it is |
|---|---|
| `PolyglotDesk.java` | The desk graph, the Embabel fare auditor, and the application that holds both |
| `peers/desk_peer.rb` | The Ruby peer: serves `bus`, calls the desk |
| `../springai-agent-desk/python/rail_peer.py` | The Python peer: serves `rail`, calls the desk |
| `agentspaces-typescript/demo/desk-peer.ts` | The TypeScript peer: serves `ferry`, calls the desk |
| `agentspaces-rust/examples/desk-peer` | The Rust peer: serves `coach`, calls the desk |
| `PolyglotDeskTest.java` | Runs all of them in one group and checks every answer |

## Run it

Build the clients first:

```bash
(cd ../../../agentspaces-typescript && npm test)          # builds build/demo/desk-peer.js
(cd ../../../agentspaces-rust && cargo build -p desk-peer)
```

Then run the test. It needs Python with `cryptography` (`$PYTHON`) and Ruby 3.3 or later (`$RUBY`).

```bash
mvn -q -Pexamples -pl examples/springai-agent-desk,examples/springai-agent-polyglot test -Dtest=PolyglotDeskTest \
    -Dsurefire.failIfNoSpecifiedTests=false -Dpolyglot.required=true
```

Without `-Dpolyglot.required=true`, a missing client skips the test instead of failing it.
