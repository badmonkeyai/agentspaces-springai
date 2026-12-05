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

import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Whether this replica's build can continue a run from another build's checkpoint (srad/agentspaces-springai-agent.md
 * §3.9, decision 4). Three checks, cheapest first: the same graph fingerprint resumes at once; otherwise the
 * checkpoint's version must lie in {@code [compatibleFrom, version]} (a newer build continues an older run of the same
 * major line, never the reverse), and the step the checkpoint stopped at must still exist with the same output type.
 *
 * <p>The fingerprint hashes what Spring AI Agent exposes: the agent's class, input and output types, and for a
 * {@link GraphAgent} each node's name, input and output types and context type. Edges and conditions are not public,
 * so a change to them alone leaves the fingerprint the same; the version declaration covers that case.
 */
public final class CheckpointCompatibility {

    private final String fingerprint;
    private final String version;
    private final String compatibleFrom;
    private final Graph<?, ?> graph; // null for an agent that is not a graph
    private final String serving;

    /**
     * The compatibility of one served agent's build.
     *
     * @param serving the serving's name, the first name of its resume paths below the root
     * @param agent   the user's agent
     * @param version its declared version
     * @param from    its declared compatibility floor
     * @param saa     the Spring AI Agent version
     */
    public CheckpointCompatibility(String serving, Agent<?, ?> agent, String version, String from, String saa) {
        this.serving = Objects.requireNonNull(serving, "serving");
        this.version = Objects.requireNonNull(version, "version");
        this.compatibleFrom = Objects.requireNonNull(from, "from");
        this.graph = agent instanceof GraphAgent<?, ?> g ? g.getGraph() : null;
        this.fingerprint = fingerprint(agent, saa);
    }

    /** This build's graph fingerprint. */
    public String fingerprint() {
        return fingerprint;
    }

    /**
     * The output type of the step a resume path stops at, when this build's graph has it.
     *
     * @param resumePath a checkpoint's path
     * @return the type name, or empty
     */
    public String schemaOf(String resumePath) {
        return stepOf(resumePath).map(n -> n.getOutputType().getType().getTypeName()).orElse("");
    }

    /**
     * Checks a checkpoint against this build.
     *
     * @param checkpoint the run's newest checkpoint
     * @return empty when this build continues it, else the first difference
     */
    public Optional<String> refuse(AgentCheckpoint checkpoint) {
        if (fingerprint.equals(checkpoint.fingerprint())) {
            return Optional.empty();
        }
        String written = checkpoint.agentVersion();
        if (compare(written, compatibleFrom) < 0) {
            return Optional.of("checkpoint version " + written + " is older than this build's compatible-from "
                    + compatibleFrom);
        }
        if (compare(written, version) > 0) {
            return Optional.of("checkpoint version " + written + " is newer than this build's " + version);
        }
        if (graph != null && !checkpoint.resumeSchema().isEmpty()) {
            Optional<Node<?, ?>> step = stepOf(checkpoint.resumePath());
            if (step.isEmpty()) {
                return Optional.of("the step '" + checkpoint.resumePath() + "' is not in this build's graph");
            }
            String local = step.get().getOutputType().getType().getTypeName();
            if (!local.equals(checkpoint.resumeSchema())) {
                return Optional.of("the step '" + checkpoint.resumePath() + "' returns " + local + " here, not "
                        + checkpoint.resumeSchema());
            }
        }
        return Optional.empty();
    }

    /**
     * The node an interrupt was raised in: the last name of its path, looked up in this build's graph (SAA-H-06).
     *
     * @param interruptPath the path Spring AI Agent reports on the interrupt
     * @return the node, or empty for an agent without a graph or a path naming no node
     */
    public Optional<Node<?, ?>> interruptNode(String interruptPath) {
        if (graph == null || interruptPath == null || interruptPath.isEmpty()) {
            return Optional.empty();
        }
        String[] names = interruptPath.split("/");
        String step = names[names.length - 1];
        return graph.getNodes().stream().filter(n -> n.getName().equals(step)).findFirst().map(n -> (Node<?, ?>) n);
    }

    /** The node a resume path names: the first name after the serving's, looked up in this build's graph. */
    private Optional<Node<?, ?>> stepOf(String resumePath) {
        if (graph == null || resumePath.isEmpty()) {
            return Optional.empty();
        }
        List<String> names = List.of(resumePath.split("/"));
        int at = names.indexOf(serving);
        String step = at >= 0 && at + 1 < names.size() ? names.get(at + 1) : names.get(names.size() - 1);
        return graph.getNodes().stream().filter(n -> n.getName().equals(step)).findFirst().map(n -> (Node<?, ?>) n);
    }

    static String fingerprint(Agent<?, ?> agent, String saa) {
        StringBuilder shape = new StringBuilder("saa=").append(saa).append(";class=").append(agent.getClass().getName())
                .append(";in=").append(agent.getInputType().getType().getTypeName())
                .append(";out=").append(agent.getOutputType().getType().getTypeName());
        if (agent instanceof GraphAgent<?, ?> g) {
            g.getGraph().getNodes().stream().sorted(Comparator.comparing(Node::getName)).forEach(n -> shape
                    .append(";node=").append(n.getName())
                    .append(':').append(n.getInputType().getType().getTypeName())
                    .append("->").append(n.getOutputType().getType().getTypeName())
                    .append('@').append(n.getContextType() == null ? "" : n.getContextType().getName()));
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(shape.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Compares semantic versions by major, minor and patch; a pre-release or build suffix is ignored. */
    static int compare(String a, String b) {
        int[] x = parts(a);
        int[] y = parts(b);
        for (int i = 0; i < 3; i++) {
            if (x[i] != y[i]) {
                return Integer.compare(x[i], y[i]);
            }
        }
        return 0;
    }

    private static int[] parts(String version) {
        String core = version.split("[-+]", 2)[0];
        String[] p = core.split("\\.");
        int[] out = new int[3];
        for (int i = 0; i < 3 && i < p.length; i++) {
            try {
                out[i] = Integer.parseInt(p[i]);
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }
}
