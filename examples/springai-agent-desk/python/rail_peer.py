# Copyright 2026 Bad Monkey, Inc.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""The desk's Python peer: it serves the ``rail`` action the desk's graph calls through a fleet agent, and it can
call the desk itself, as any client would, with no Spring AI Agent knowledge.

    python rail_peer.py <host> <port> <founding>

It prints one JSON line per event: ``{"ready": ...}`` once bound, ``{"served": "<trip>"}`` per rail option, and for
a ``call <trip> <text...>`` line on stdin, ``{"rebooking": {...}}`` (or ``{"error": ...}``). ``quit`` ends it.
"""

import json
import os
import pathlib
import sys
import time
from dataclasses import asdict, dataclass

# The Python client: $AGENTSPACES_PYTHON (the container sets it), else the workspace copy beside this repository.
ROOT = pathlib.Path(os.environ.get("AGENTSPACES_PYTHON")
                    or pathlib.Path(__file__).resolve().parents[4] / "agentspaces-python")
sys.path.insert(0, str(ROOT))

from agentspaces.agents import Binder, agent, space_take  # noqa: E402
from agentspaces.capabilities.remote import actions, invoke  # noqa: E402
from agentspaces.identity import Identity, group_id_from_founding  # noqa: E402
from agentspaces.peer import Peer  # noqa: E402
from agentspaces.space import entry  # noqa: E402

# The Java records' schema names: binary class name plus #v1.
DESK = "ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet$"


@entry(DESK + "TravelerMessage#v1")
@dataclass
class TravelerMessage:
    traveler: str
    text: str


@entry(DESK + "Disruption#v1")
@dataclass
class Disruption:
    trip: str
    cause: str


@entry(DESK + "Option#v1")
@dataclass
class Option:
    trip: str
    carrier: str
    price: int


@entry(DESK + "Rebooking#v1")
@dataclass
class Rebooking:
    trip: str
    carrier: str
    price: int
    status: str


def say(**fields) -> None:
    print(json.dumps(fields, separators=(",", ":")), flush=True)


@agent("rail", description="Rebooks on rail", goals=["rebook"])
class Rail:
    @space_take("desk", lease="90s", poll_timeout="300ms", description="Finds a rail option")
    def rail(self, disruption: Disruption) -> Option:
        say(served=disruption.trip)
        return Option(disruption.trip, "rail ICE 578", 120)


def call_desk(peer: Peer, traveler: str, text: str) -> None:
    """Calls the desk like any card action: the served agent's card lists it as an addressed take."""
    deadline = time.monotonic() + 60
    desk = None
    while desk is None and time.monotonic() < deadline:
        peer.pull_ads()
        desk = next((a for a in actions(peer) if a.name == "disruption-desk"), None)
        if desk is None:
            time.sleep(0.5)
    if desk is None:
        say(error="no card offers disruption-desk")
        return
    result = invoke(peer, desk, TravelerMessage(traveler, text), result_type=Rebooking, timeout_seconds=120)
    if result is None:
        say(error="no rebooking within the timeout")
    else:
        say(rebooking=asdict(result))


def main() -> int:
    host, port, founding = sys.argv[1:4]
    peer = Peer(Identity.generate(), group_id_from_founding(founding.encode("utf-8")))
    deadline = time.monotonic() + 60
    while True:  # the seed may still be starting (a container started first, say)
        try:
            peer.connect(host, int(port))
            break
        except OSError:
            if time.monotonic() > deadline:
                raise
            time.sleep(1.0)
    time.sleep(1.0)
    peer.pull_ads()
    bound = Binder(peer, agent_name="rail").bind(Rail())
    say(ready=True, agent=bound.card["agent"])
    try:
        for line in sys.stdin:
            words = line.split()
            if not words:
                continue
            if words[0] == "quit":
                break
            if words[0] == "call" and len(words) >= 3:
                call_desk(peer, "py-" + words[1], " ".join(words[2:]))
    finally:
        bound.close()
        peer.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
