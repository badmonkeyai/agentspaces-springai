# frozen_string_literal: true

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

# The Ruby peer of the polyglot desk: it serves the +bus+ branch the desk's
# graph asks through a fleet agent, and for each "call <trip> <text...>" line on
# stdin it calls the desk like any card action.
#
#   ruby desk_peer.rb <host:port> <founding>
#
# One JSON line per event: {"ready":true}, {"served":"<trip>"} per bus option,
# {"rebooking":{...}} (or {"error":...}) per call. "quit" ends it.

$LOAD_PATH.unshift(ENV.fetch("AGENTSPACES_RB_LIB") { File.expand_path("../../../../agentspaces-rb/gems/agentspaces/lib", __dir__) })
require "agentspaces"
require "json"
$stdout.sync = true

DESK = "ai.badmonkey.agentspaces.examples.springai.desk.DeskFleet$"
TravelerMessage = AgentSpaces::Entry.define("#{DESK}TravelerMessage#v1", traveler: String, text: String)
Disruption = AgentSpaces::Entry.define("#{DESK}Disruption#v1", trip: String, cause: String)
DeskOption = AgentSpaces::Entry.define("#{DESK}Option#v1", trip: String, carrier: String, price: Integer)
Rebooking = AgentSpaces::Entry.define("#{DESK}Rebooking#v1", trip: String, carrier: String, price: Integer,
                                                             status: String)

def say(**fields) = puts(JSON.generate(fields))

class Bus
  include AgentSpaces::Agent
  agent "bus", description: "Rebooks on a bus", goals: ["rebook"]

  # Its own space: a plain take claims every entry of its type in its space, so each branch has one.
  take Disruption, space: "bus", lease: "90s", poll_timeout: "300ms", produces: DeskOption
  def bus(disruption)
    say(served: disruption.trip)
    DeskOption.new(trip: disruption.trip, carrier: "bus (Ruby) B7", price: 95)
  end
end

def call_desk(peer, traveler, text)
  actions = AgentSpaces::Capabilities::RemoteActions
  deadline = Process.clock_gettime(Process::CLOCK_MONOTONIC) + 60
  desk = nil
  while desk.nil? && Process.clock_gettime(Process::CLOCK_MONOTONIC) < deadline
    desk = actions.actions(peer).find { |a| a.name == "disruption-desk" }
    sleep 0.5 if desk.nil?
  end
  return say(error: "no card offers disruption-desk") if desk.nil?

  result = actions.invoke(peer, desk, TravelerMessage.new(traveler: traveler, text: text), result_type: Rebooking,
                                                                                          timeout_seconds: 120)
  if result.nil?
    say(error: "no rebooking within the timeout")
  else
    say(rebooking: { trip: result.trip, carrier: result.carrier, price: result.price, status: result.status })
  end
end

seed, founding = ARGV
peer = AgentSpaces.start(group: "springai-agent-desk", founding: founding, seeds: [seed])
bound = peer.bind(Bus.new)
say(ready: true, agent: bound.card["agent"])
begin
  $stdin.each_line do |line|
    words = line.split
    next if words.empty?
    break if words[0] == "quit"

    call_desk(peer, "rb-#{words[1]}", words[2..].join(" ")) if words[0] == "call" && words.size >= 3
  end
ensure
  bound.close
  peer.close
end
