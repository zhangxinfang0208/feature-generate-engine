package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.PositionIntersection;
import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.ProjectionMode;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.builtin.TimeBucketKernel;
import com.example.featuredag.operator.builtin.CalculateDeltaSequenceOperator;
import com.example.featuredag.operator.builtin.AddOperator;
import com.example.featuredag.operator.builtin.GroupCountConcatOperator;
import com.example.featuredag.operator.builtin.GroupedZip;
import com.example.featuredag.operator.builtin.LogBaseOperator;
import com.example.featuredag.operator.builtin.ToBigintOperator;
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

    private final AddOperator add = new AddOperator();
    private final LogBaseOperator log = new LogBaseOperator();
    private final ToBigintOperator cast = new ToBigintOperator();
    private final GroupCountConcatOperator groupCount = new GroupCountConcatOperator();

    @Override public void validate(PhysicalNode node) {
        Object config = node.executorConfig().get("transform");
        int slots = node.inputSlots().size();
        if (node.logicalValueShape() == ValueShape.SEQUENCE) {
            if (config instanceof SequenceTransform.TimeBucket && (slots == 6 || slots == 7)
                    && node.executionStage() == ExecutionStage.CANDIDATE_BATCH) return;
            if (config instanceof SequenceTransform.GroupZip && slots == 2
                    && node.executionStage() == ExecutionStage.REQUEST_SHARED) return;
        }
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
        RowEvaluator evaluator = new RowEvaluator(transform, inputs, node, context, state);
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
        private final int limit;
        private final TimeBucketRows buckets;
        private final List<String> zipColumns;
        private String operator;

        RowEvaluator(SequenceTransform transform, ValueHandle[] inputs, PhysicalNode node,
                ExecutionContext context, RuntimeNodeState state) {
            this.limit = (Integer) node.executorConfig().getOrDefault("terminalLimit", Integer.MAX_VALUE);
            this.buckets = transform instanceof SequenceTransform.TimeBucket
                    ? new TimeBucketRows(node, context, state, ((SequenceTransform.TimeBucket) transform).kernel()) : null;
            this.zipColumns = sharedZipColumns(transform, inputs, node);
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
            if (buckets != null) return timeBucket(group, (SequenceTransform.TimeBucket) transform);
            if (transform instanceof SequenceTransform.GroupZip) {
                operator = ((SequenceTransform.GroupZip) transform).zip();
                List<String> result = GroupedZip.tryEvaluate(values[0], values[1], limit);
                if (result != null) return result;
                Object joined = zip.evaluate(Arrays.asList(values));
                operator = transform.operator();
                return groupCount.evaluate(Collections.singletonList(joined));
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
                case ZIP:
                    if (zipColumns != null && args.get(2) instanceof TimeBucketRows.Selection) {
                        TimeBucketRows.Selection selection = (TimeBucketRows.Selection) args.get(2);
                        List<String> result = selection.zip(zipColumns, values[1],
                                (List<?>) args.get(0), (List<?>) args.get(1), limit);
                        if (result != null) return result;
                    }
                    return zip.evaluate(args);
                default: throw new AssertionError(projection.mode());
            }
        }

        private Object timeBucket(int group, SequenceTransform.TimeBucket spec) {
            operator = spec.stage(0);
            List<?> selected = (List<?>) slice.evaluate(Arrays.asList(values[1], values[0]));
            operator = spec.stage(1);
            if (values[0] instanceof List<?> && values[1] instanceof List<?>
                    && (!(values[0] instanceof OperatorSequence) || values[0] instanceof SequenceList<?>)) {
                Object output = buckets.select(group, (List<?>) values[1], (List<?>) values[0], selected, values[2]);
                if (output instanceof TimeBucketKernel.Failure) {
                    TimeBucketKernel.Failure error = (TimeBucketKernel.Failure) output;
                    operator = spec.stage(error.stage());
                    throw error.cause();
                }
                return output;
            }
            // 外部双协议视图的 elementAt 可能与 get 不同，沿用原算子。
            Object deltas = delta.evaluate(values.length == 7 ? Arrays.asList(selected, values[2], values[6])
                    : Arrays.asList(selected, values[2]));
            operator = spec.stage(2);
            Object adjusted = add.evaluate(Arrays.asList(deltas, values[3]));
            operator = spec.stage(3);
            Object logged = log.evaluate(Arrays.asList(adjusted, values[4], values[5]));
            operator = spec.stage(4);
            return cast.evaluate(Collections.singletonList(logged));
        }
    }

    private static List<String> sharedZipColumns(SequenceTransform transform, ValueHandle[] inputs, PhysicalNode node) {
        if (!(transform instanceof Projection) || inputs.length != 5) return null;
        Projection projection = (Projection) transform;
        List<SequenceTransform.Column> columns = projection.columns();
        List<String> slots = node.inputSlots();
        if (projection.mode() != ProjectionMode.ZIP || columns.size() != 3
                || !columns.get(0).sliced() || !columns.get(1).sliced() || columns.get(2).sliced()
                || !slots.get(1).equals(slots.get(3)) || isCandidate(inputs[0]) || isCandidate(inputs[2])) return null;
        return Arrays.asList(slots.get(0), slots.get(2));
    }

    private static boolean isCandidate(ValueHandle value) {
        return value instanceof CandidateBatchValue || value instanceof CandidateVectorValue;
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
