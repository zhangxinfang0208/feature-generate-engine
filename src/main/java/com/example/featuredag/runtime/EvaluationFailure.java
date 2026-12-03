package com.example.featuredag.runtime;

import java.util.Objects;

/** 仅在运行时内部传播的算子失败，公共输出和普通观测不暴露原因，显式值 trace 可读取首个本节点失败。 */
final class EvaluationFailure {
    private final RuntimeException cause;
    private final String physicalNodeId;
    private final String location;
    private final String operatorName;

    private EvaluationFailure(
            String physicalNodeId,
            String location,
            String operatorName,
            RuntimeException cause) {
        this.operatorName = operatorName;
        this.physicalNodeId = Objects.requireNonNull(physicalNodeId, "physicalNodeId");
        this.location = Objects.requireNonNull(location, "location");
        this.cause = Objects.requireNonNull(cause, "cause");
    }

    static EvaluationFailure single(String physicalNodeId, RuntimeException cause) {
        return new EvaluationFailure(physicalNodeId, "scalar value", null, cause);
    }

    static EvaluationFailure batch(
            String physicalNodeId,
            String location,
            RuntimeException cause) {
        return new EvaluationFailure(physicalNodeId, location, null, cause);
    }

    static EvaluationFailure operatorRow(
            String physicalNodeId, String location, String operatorName, RuntimeException cause) {
        return new EvaluationFailure(physicalNodeId, location,
                Objects.requireNonNull(operatorName, "operatorName"), cause);
    }

    String physicalNodeId() { return physicalNodeId; }
    String location() { return location; }
    RuntimeException cause() { return cause; }

    FeatureEvaluationException toFeatureException(String featureName) {
        RuntimeException reportedCause = operatorName == null
                ? cause : batchRowException(operatorName, location, cause);
        return new FeatureEvaluationException(featureName, physicalNodeId, location, reportedCause);
    }

    static IllegalArgumentException batchRowException(String operatorName, String location, Throwable cause) {
        return new IllegalArgumentException(
                "Operator " + operatorName + " failed for " + location + ": " + cause.getMessage(), cause);
    }

    @Override
    public String toString() {
        return "<operator-failure>";
    }
}
