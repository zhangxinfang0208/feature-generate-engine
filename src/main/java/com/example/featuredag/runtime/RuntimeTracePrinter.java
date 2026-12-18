package com.example.featuredag.runtime;

import com.example.featuredag.physical.ExecutorType;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.PhysicalPlan;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Objects;

/** 将一次执行的物理节点输入、输出和状态格式化为便于人工检查的文本。 */
public final class RuntimeTracePrinter {
    public static final int DEFAULT_MAX_VALUE_LENGTH = 2_000;

    private RuntimeTracePrinter() {}

    public static String print(
            String executionId,
            PhysicalPlan plan,
            ExecutionResult result) {
        return print(executionId, plan, result, DEFAULT_MAX_VALUE_LENGTH);
    }

    public static String print(
            String executionId,
            PhysicalPlan plan,
            ExecutionResult result,
            int maxValueLength) {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(result, "result");
        if (maxValueLength <= 0) {
            throw new IllegalArgumentException("maxValueLength must be positive");
        }

        Map<String, PhysicalNode> producersBySlot = new LinkedHashMap<>();
        // 仅显式打印 Trace 时汇总依赖。同一节点重复读同一槽只算一个消费者。
        Map<String, Integer> consumers = new LinkedHashMap<>();
        Map<String, Set<String>> scopes = new LinkedHashMap<>();
        for (PhysicalNode node : plan.nodes()) {
            Set<String> dependencies = new LinkedHashSet<>();
            Object declared = node.executorConfig().get("entityScopes");
            if (declared instanceof List<?>) {
                for (Object scope : (List<?>) declared) dependencies.add(String.valueOf(scope));
            }
            for (String input : new LinkedHashSet<>(node.inputSlots())) {
                consumers.merge(input, 1, Integer::sum);
                if (scopes.containsKey(input)) dependencies.addAll(scopes.get(input));
            }
            scopes.put(node.outputSlot(), dependencies);
            producersBySlot.put(node.outputSlot(), node);
        }

        StringBuilder builder = new StringBuilder();
        builder.append("Runtime Trace ")
                .append(executionId)
                .append(" [plan=")
                .append(plan.planId())
                .append("]\n");
        for (PhysicalNode node : plan.nodes()) {
            RuntimeNodeState state = result.nodeStates().get(node.physicalNodeId());
            builder.append("- ")
                    .append(node.physicalNodeId())
                    .append(" executor=")
                    .append(node.executorId())
                    .append(" logical=")
                    .append(node.logicalNodeIds())
                    .append(" status=")
                    .append(state == null ? ExecutionStatus.NOT_STARTED : state.status())
                    .append('\n');
            builder.append("  executionStage=").append(node.executionStage())
                    .append(" entityScopes=").append(scopes.get(node.outputSlot()))
                    .append(" consumerCount=").append(consumers.getOrDefault(node.outputSlot(), 0))
                    .append('\n');
            if (state != null && (node.executorType() == ExecutorType.GENERIC_OPERATOR
                    || node.executorType() == ExecutorType.SPECIALIZED)) {
                builder.append("  invocationKind=")
                        .append(state.operatorInvocationKind() == null ? "NONE" : state.operatorInvocationKind())
                        .append(" batchDomain=").append(state.batchDomain() == null ? "N/A" : state.batchDomain())
                        .append(" batchRowCount=").append(state.batchRowCount())
                        .append(" effectiveRows=").append(state.effectiveRows())
                        .append(" kernelInvocationCount=").append(state.kernelInvocationCount())
                        .append('\n');
            }
            Object operatorName = node.executorConfig().get("operatorName");
            if (operatorName != null) {
                builder.append("  operator=").append(operatorName).append('\n');
            }
            for (String inputSlot : node.inputSlots()) {
                PhysicalNode producer = producersBySlot.get(inputSlot);
                RuntimeNodeState producerState = producer == null
                        ? null
                        : result.nodeStates().get(producer.physicalNodeId());
                builder.append("  input ")
                        .append(inputSlot)
                        .append(" <- ")
                        .append(producer == null ? "<external>" : producer.physicalNodeId())
                        .append(" = ")
                        .append(formatValue(
                                producerState == null ? null : producerState.resultHandle(),
                                maxValueLength))
                        .append('\n');
            }
            builder.append("  output ")
                    .append(node.outputSlot())
                    .append(" = ")
                    .append(formatValue(
                            state == null ? null : state.resultHandle(),
                            maxValueLength))
                    .append('\n');
            if (state != null) {
                builder.append("  durationNanos=")
                        .append(state.durationNanos())
                        .append(" cacheHit=")
                        .append(state.cacheHit())
                        .append(" cacheLookups=").append(state.cacheStats().values().stream()
                                .mapToLong(CacheStats::lookups).sum())
                        .append('\n');
                Map<CacheKind, CacheStats> stats = state.cacheStats();
                if (stats.containsKey(CacheKind.ELEMENT_WISE)) {
                    builder.append("  elementPositions=").append(state.dedupInputCount())
                            .append(" elementComputed=").append(state.uniqueInputCount())
                            .append('\n');
                }
                if (stats.containsKey(CacheKind.TIME_BUCKET)) {
                    builder.append("  timeBucketPositions=").append(state.dedupInputCount())
                            .append(" timeBucketComputed=").append(state.uniqueInputCount())
                            .append('\n');
                }
                if (state.operatorFailureCount() > 0) {
                    builder.append("  operatorFailureCount=").append(state.operatorFailureCount());
                    EvaluationFailure first = firstLocalFailure(state);
                    if (first != null) {
                        builder.append(" firstFailureLocation=").append(singleLine(first.location(), maxValueLength))
                                .append(" cause=").append(first.cause().getClass().getName());
                        String message = first.cause().getMessage();
                        if (message != null) builder.append(": ").append(singleLine(message, maxValueLength));
                    }
                    builder.append('\n');
                }
                if (state.error() != null) {
                    builder.append("  error=")
                            .append(state.error().getClass().getName())
                            .append(": ")
                            .append(state.error().getMessage())
                            .append('\n');
                }
            }
        }
        return builder.toString();
    }

    // 批输出可能同时包含上游失败和本节点失败，按原行顺序只取本节点的首例。
    private static EvaluationFailure firstLocalFailure(RuntimeNodeState state) {
        if (state.resultHandle() == null) return null;
        Object raw = state.resultHandle().raw();
        if (raw instanceof EvaluationFailure) {
            return (EvaluationFailure) raw;
        }
        if (raw instanceof List<?>) {
            for (Object row : (List<?>) raw) {
                if (!(row instanceof EvaluationFailure)) continue;
                EvaluationFailure failure = (EvaluationFailure) row;
                if (state.physicalNodeId().equals(failure.physicalNodeId())) return failure;
            }
        }
        return null;
    }

    private static String singleLine(String text, int maxLength) {
        return truncate(text, maxLength).replace('\r', ' ').replace('\n', ' ');
    }

    private static String formatValue(ValueHandle handle, int maxValueLength) {
        if (handle == null) return "<not produced>";
        Object value;
        try {
            value = new ExternalValueMaterializer().materialize(handle);
        } catch (RuntimeException unsupported) {
            Object raw = handle.raw();
            value = raw == handle
                    ? "<" + handle.getClass().getSimpleName() + ">"
                    : raw;
        }
        return truncate(String.valueOf(value), maxValueLength);
    }

    private static String truncate(String text, int maxValueLength) {
        if (text.length() <= maxValueLength) return text;
        return text.substring(0, maxValueLength)
                + "...<truncated, totalChars=" + text.length() + ">";
    }
}
