package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.IntersectionMode;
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
import java.util.Collections;
import java.util.List;

/** 按计划的输入槽读取请求组或候选行。所有行缓冲区只在一次同步调用内复用。 */
public final class SequenceTransformExecutor implements PhysicalExecutor {
    private final SliceByIndicesOperator slice = new SliceByIndicesOperator();
    private final ZipConcatOperator zip = new ZipConcatOperator();
    private final CalculateDeltaSequenceOperator delta = new CalculateDeltaSequenceOperator();

    @Override public void validate(PhysicalNode node) {
        Object config = node.executorConfig().get("transform");
        if (config instanceof Intersection && node.inputSlots().size() == 2) {
            Intersection intersection = (Intersection) config;
            ValueShape expected = intersection.mode() == IntersectionMode.COUNT
                    ? ValueShape.SCALAR : ValueShape.SEQUENCE;
            if (node.logicalValueShape() == expected) return;
        }
        if (config instanceof Projection && node.logicalValueShape() == ValueShape.SEQUENCE) {
            Projection projection = (Projection) config;
            int input = 0;
            for (SequenceTransform.Column column : projection.columns()) {
                if (column.input() != input) throw new IllegalArgumentException("Invalid projection column " + column);
                input += column.sliced() ? 2 : 1;
            }
            if (projection.columns().size() >= 2 && input == node.inputSlots().size()) return;
        }
        throw new IllegalArgumentException("Invalid sequence transform: " + node.physicalNodeId());
    }

    @Override
    public ValueHandle execute(PhysicalNode node, ExecutionContext context, RuntimeNodeState state) {
        SequenceTransform transform = (SequenceTransform) node.executorConfig().get("transform");
        boolean candidate = node.executionStage() == ExecutionStage.CANDIDATE_BATCH;
        ValueHandle[] inputs = new ValueHandle[node.inputSlots().size()];
        MissingRows missing = context.missingRows(node.outputSlot());
        for (int i = 0; i < inputs.length; i++) {
            inputs[i] = context.requireSlot(node.inputSlots().get(i));
            // 与 DagRuntime 的通用路径一致。单请求的共享失败只回退一次，部分缺失仍需逐行处理。
            if (inputs[i] instanceof FailedValueHandle && !context.isOnlineBatch() && missing == null) {
                FailedValueHandle failed = (FailedValueHandle) inputs[i];
                return new FailedValueHandle(node.logicalValueShape(), failed.failure());
            }
        }
        RowEvaluator evaluator = new RowEvaluator(transform, inputs);
        int size = candidate ? context.candidateCount() : context.onlineGroupCount();
        List<Object> output = new ArrayList<Object>(size);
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
        ValueShape shape = node.logicalValueShape();
        if (candidate) return context.isOnlineBatch() ? CandidateBatchValue.owned(output, shape)
                : CandidateVectorValue.owned(output);
        if (context.isOnlineBatch()) return RequestBatchValue.owned(output, shape);
        Object result = output.get(0);
        if (result instanceof EvaluationFailure) return new FailedValueHandle(shape, (EvaluationFailure) result);
        return result instanceof List<?> ? ListSequenceValue.forExecution(context.executionId(), (List<?>) result)
                : new ScalarValue(result);
    }

    private final class RowEvaluator {
        private final SequenceTransform transform;
        private final ValueHandle[] inputs;
        private final Object[] values;
        private final List<Object> args;
        private final List<Object> sliceArgs;
        private String operator;

        RowEvaluator(SequenceTransform transform, ValueHandle[] inputs) {
            this.transform = transform;
            this.inputs = inputs;
            this.values = new Object[inputs.length];
            this.args = transform instanceof Projection
                    ? Arrays.asList(new Object[((Projection) transform).columns().size()])
                    : Collections.emptyList();
            // 每个切片比一个普通列多占一个下标槽。SliceByIndicesOperator 同步读取参数。
            this.sliceArgs = transform instanceof Projection && inputs.length > args.size()
                    ? Arrays.asList(new Object[2]) : Collections.emptyList();
        }

        Object evaluate(int group, int row) {
            operator = transform.operator();
            for (int i = 0; i < inputs.length; i++) {
                values[i] = inputValue(inputs[i], group, row);
                if (values[i] instanceof EvaluationFailure) return values[i];
            }
            if (transform instanceof Intersection) {
                return PositionIntersection.merge(values[0], values[1], ((Intersection) transform).mode());
            }
            Projection projection = (Projection) transform;
            for (int i = 0; i < projection.columns().size(); i++) {
                SequenceTransform.Column column = projection.columns().get(i);
                int input = column.input();
                Object value = values[input];
                if (column.sliced()) {
                    // 复用切片的下标校验和只读视图，不创建中间候选列。
                    operator = column.sliceOperator();
                    sliceArgs.set(0, value);
                    sliceArgs.set(1, values[input + 1]);
                    value = slice.evaluate(sliceArgs);
                }
                args.set(i, value);
            }
            operator = projection.operator();
            switch (projection.mode()) {
                case DELTA: return delta.evaluate(args);
                case ZIP: return zip.evaluate(args);
                default: throw new AssertionError(projection.mode());
            }
        }
    }

    private static Object inputValue(ValueHandle input, int group, int row) {
        if (input instanceof CandidateBatchValue) return ((CandidateBatchValue) input).valueAt(row);
        if (input instanceof CandidateVectorValue) return ((CandidateVectorValue) input).valueAt(row);
        if (input instanceof RequestBatchValue) return ((RequestBatchValue) input).valueAt(group);
        return input.raw();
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
