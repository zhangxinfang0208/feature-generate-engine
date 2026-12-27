package com.example.featuredag.logical;

import java.util.Objects;

public final class NodeInput {
    private final String nodeId;
    private final int inputPort;
    private final String argumentName;

    public NodeInput(String nodeId, int inputPort, String argumentName) {
        Objects.requireNonNull(nodeId, "nodeId");
        if (inputPort < 0) {
            throw new IllegalArgumentException("inputPort must be >= 0");
        }
        this.nodeId = nodeId;
        this.inputPort = inputPort;
        this.argumentName = argumentName;
    }

    public static NodeInput positional(String nodeId, int inputPort) {
        return new NodeInput(nodeId, inputPort, null);
    }

    public String nodeId() {
        return nodeId;
    }

    public int inputPort() {
        return inputPort;
    }

    public String argumentName() {
        return argumentName;
    }

    public String getNodeId() { return nodeId; }
    public int getInputPort() { return inputPort; }
    public String getArgumentName() { return argumentName; }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof NodeInput)) {
            return false;
        }
        NodeInput that = (NodeInput) other;
        return inputPort == that.inputPort
                && Objects.equals(nodeId, that.nodeId)
                && Objects.equals(argumentName, that.argumentName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(nodeId, inputPort, argumentName);
    }

    @Override
    public String toString() {
        return "NodeInput[nodeId=" + nodeId
                + ", inputPort=" + inputPort
                + ", argumentName=" + argumentName + "]";
    }
}
