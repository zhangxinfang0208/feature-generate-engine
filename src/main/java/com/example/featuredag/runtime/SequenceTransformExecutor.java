package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.PositionIntersection;
import com.example.featuredag.operator.builtin.CalculateDeltaSequenceOperator;
import com.example.featuredag.operator.builtin.SliceByIndicesOperator;
import com.example.featuredag.operator.builtin.ZipConcatOperator;
import com.example.featuredag.physical.ExecutionStage;
import com.example.featuredag.physical.PhysicalNode;
import com.example.featuredag.physical.rewrite.SequenceTransform;
import com.example.featuredag.physical.rewrite.SequenceTransform.Intersection;
import com.example.featuredag.physical.rewrite.SequenceTransform.Projection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 按计划的输入槽读取请求组或候选行。所有行缓冲区只在一次同步调用内复用。 */
public final class SequenceTransformExecutor implements PhysicalExecutor {
    private final SliceByIndicesOperator slice = new SliceByIndicesOperator();
    private final ZipConcatOperator zip = new ZipConcatOperator();
    private final CalculateDeltaSequenceOperator delta = new CalculateDeltaSequenceOperator();

    @Override public void validate(PhysicalNode node) {
        Object config = node.executorConfig().get("transform");
        if (config instanceof Intersection intersection && node.inputSlots().size() == 2) {
            var expected = switch (intersection.mode()) {
                case COUNT -> ValueShape.SCALAR;
                case POSITIONS -> ValueShape.SEQUENCE;
            };
            if (node.logicalValueShape() == expected) return;
        }
        if (config instanceof Projection projection && projection.columns().size() >= 2
                && node.logicalValueShape() == ValueShape.SEQUENCE) {
            int input = 0;
            for (var column : projection.columns()) {
                if (column.input() != input) throw new IllegalArgumentException("Invalid projection column " + column);
                input += column.sliced() ? 2 : 1;
            }
            if (input == node.inputSlots().size()) return;
        }
        throw new IllegalArgumentException("Invalid sequence transform: " + node.physicalNodeId());
    }

    @Override
    public ValueHandle execute(PhysicalNode node, ExecutionContext context, RuntimeNodeState state) {
        var transform = (SequenceTransform) node.executorConfig().get("transform");
        boolean candidate = node.executionStage() == ExecutionStage.CANDIDATE_BATCH;
        var inputs = new ValueHandle[node.inputSlots().size()];
        var missing = context.missingRows(node.outputSlot());
        for (int i = 0; i < inputs.length; i++) {
            inputs[i] = context.requireSlot(node.inputSlots().get(i));
            // 与 DagRuntime 的通用路径一致。单请求的共享失败只回退一次，部分缺失仍需逐行处理。
            if (inputs[i] instanceof FailedValueHandle failed && !context.isOnlineBatch() && missing == null) {
                return new FailedValueHandle(node.logicalValueShape(), failed.failure());
            }
        }
        var evaluator = new RowEvaluator(transform, inputs);
        int size = candidate ? context.candidateCount() : context.onlineGroupCount();
        var output = new ArrayList<Object>(size);
        for (int group = 0; group < context.onlineGroupCount(); group++) {
            int start = candidate ? context.candidateGroupStart(group) : group;
            int end = candidate ? context.candidateGroupEnd(group) : group + 1;
            for (int row = start; row < end; row++) {
                if (missing != null && missing.contains(row)) {
                    output.add(null);
                    continue;
                }
                try {
                    output.add(evaluator.evaluate(group, row));
                } catch (RuntimeException error) {
                    output.add(failure(node, context, state, row, evaluator.operator, error));
                }
            }
        }
        var shape = node.logicalValueShape();
        if (candidate) return context.isOnlineBatch() ? CandidateBatchValue.owned(output, shape)
                : CandidateVectorValue.owned(output);
        if (context.isOnlineBatch()) return RequestBatchValue.owned(output, shape);
        Object result = output.getFirst();
        if (result instanceof EvaluationFailure failed) return new FailedValueHandle(shape, failed);
        return result instanceof List<?> list ? ListSequenceValue.forExecution(context.executionId(), list)
                : new ScalarValue(result);
    }

    private final class RowEvaluator {
        private final SequenceTransform transform;
        private final ValueHandle[] inputs;
        private final Object[] values;
        private final List<Object> args;
        private String operator;

        RowEvaluator(SequenceTransform transform, ValueHandle[] inputs) {
            this.transform = transform;
            this.inputs = inputs;
            this.values = new Object[inputs.length];
            this.args = transform instanceof Projection projection
                    ? Arrays.asList(new Object[projection.columns().size()]) : List.of();
        }

        Object evaluate(int group, int row) {
            operator = transform.operator();
            for (int i = 0; i < inputs.length; i++) {
                values[i] = switch (inputs[i]) {
                    case CandidateBatchValue batch -> batch.valueAt(row);
                    case CandidateVectorValue vector -> vector.valueAt(row);
                    case RequestBatchValue batch -> batch.valueAt(group);
                    default -> inputs[i].raw();
                };
                if (values[i] instanceof EvaluationFailure) return values[i];
            }
            if (transform instanceof Intersection intersection) {
                return PositionIntersection.merge(values[0], values[1], intersection.mode());
            }
            var projection = (Projection) transform;
            for (int i = 0; i < projection.columns().size(); i++) {
                var column = projection.columns().get(i);
                int input = column.input();
                Object value = values[input];
                if (column.sliced()) {
                    // 复用切片的下标校验和只读视图，不创建中间候选列。
                    operator = column.sliceOperator();
                    value = slice.evaluate(Arrays.asList(value, values[input + 1]));
                }
                args.set(i, value);
            }
            operator = projection.operator();
            return switch (projection.mode()) {
                case DELTA -> delta.evaluate(args);
                case ZIP -> zip.evaluate(args);
            };
        }
    }

    private static Object failure(PhysicalNode node, ExecutionContext context, RuntimeNodeState state,
            int row, String operator, RuntimeException error) {
        if (node.executionStage() == ExecutionStage.CANDIDATE_BATCH) {
            return PhysicalExecutor.candidateFailure(context, state, row, operator, error);
        }
        state.addOperatorFailures(1);
        if (!context.isOnlineBatch()) return EvaluationFailure.single(node.physicalNodeId(), error);
        String location = "online batch group " + row + " (" + context.onlineGroupExecutionId(row) + ")";
        return EvaluationFailure.operatorRow(node.physicalNodeId(), location, operator, error);
    }
}
