#!/usr/bin/env bash
# Builds what the images copy: the example's jar and its dependencies (the 0.8.0 snapshots come from your local
# Maven repository, so build and install agentspaces-springai first), and a copy of the Python client.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
workspace="$(cd "$here/../../.." && pwd)"
cd "$here"
mvn -q -o -DskipTests package dependency:copy-dependencies -DincludeScope=runtime \
    -DoutputDirectory=target/lib
rm -rf docker/build
mkdir -p docker/build/lib docker/build/agentspaces-python
cp target/example-springai-agent-desk-*.jar docker/build/app.jar
cp target/lib/*.jar docker/build/lib/
cp python/rail_peer.py docker/build/
rsync -a --exclude tests --exclude '__pycache__' --exclude '*.egg-info' --exclude node_modules \
    "$workspace/agentspaces-python/agentspaces" "$workspace/agentspaces-python/pyproject.toml" \
    docker/build/agentspaces-python/
echo "docker/build is ready: docker compose up --build --exit-code-from caller"
