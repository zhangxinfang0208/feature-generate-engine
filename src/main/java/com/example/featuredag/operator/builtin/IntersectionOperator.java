package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.operator.OperatorSemantic;
import com.example.featuredag.operator.SequenceMatchSemantic;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.IntersectionMode;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.PositionIntersection;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 两个基础类型序列求交集，去重并保留左侧首次出现的顺序与元素。 */
public final class IntersectionOperator extends AbstractBuiltinOperator
        implements RecoverableBatchOperatorKernel, BorrowedArgumentsKernel {
    public IntersectionOperator() {
        super("intersection", 2, 2, true, true,
                Collections.<OperatorSemantic>singletonList(SequenceMatchSemantic.INTERSECTION));
    }

    @Override
    public List<String> parameterNames() {
        return Arrays.asList("left", "right");
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        for (OperatorInputMetadata input : inputs) {
            DataType type = input.outputType();
            if (input.valueShape() != ValueShape.SEQUENCE
                    || !(type.isNumeric() || type == DataType.STRING || type == DataType.BOOLEAN)) {
                throw new IllegalArgumentException(
                        "intersection expects numeric, STRING or BOOLEAN sequences");
            }
        }
        DataType left = inputs.get(0).outputType();
        DataType right = inputs.get(1).outputType();
        if (left != right && !(left.isNumeric() && right.isNumeric())) {
            throw new IllegalArgumentException("intersection requires compatible element types");
        }
        // C6：结果是左序列的去重子集，类型不变；实体域包含双方依赖。
        return OperatorSupport.passThroughInference(inputs, 0);
    }

    @Override
    public Object evaluate(List<Object> arguments) {
        Object left = arguments.get(0);
        Object right = arguments.get(1);
        if (left instanceof SequenceList.Positions && right instanceof SequenceList.Positions) {
            return PositionIntersection.merge(left, right, IntersectionMode.POSITIONS);
        }
        int leftSize = OperatorSupport.sequenceSize(left, name(), "left");
        int rightSize = OperatorSupport.sequenceSize(right, name(), "right");
        return scan(left, leftSize, right, rightSize, null);
    }

    @Override
    public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        SharedSequenceRun<Index> leftRun = new SharedSequenceRun<Index>(call, 0);
        SharedSequenceRun<Index> rightRun = new SharedSequenceRun<Index>(call, 1);
        BitSet selected = new BitSet();
        for (int row = 0; row < call.rowCount(); row++) {
            Object left = call.arguments().get(0).valueAt(row);
            Object right = call.arguments().get(1).valueAt(row);
            // 只有引擎自产的升序下标具备此保证。普通数值列表仍需去重、保序和精确比较。
            if (left instanceof SequenceList.Positions && right instanceof SequenceList.Positions) {
                result.addValue(PositionIntersection.merge(left, right, IntersectionMode.POSITIONS));
                continue;
            }
            boolean sharedLeft = leftRun.select(row, left);
            boolean sharedRight = rightRun.select(row, right);
            try {
                int leftSize = OperatorSupport.sequenceSize(left, name(), "left");
                int rightSize = OperatorSupport.sequenceSize(right, name(), "right");
                selected.clear();
                if (sharedRight && rightSize >= SharedSequenceRun.MIN_SIZE
                        && (!sharedLeft || rightSize >= leftSize)) {
                    if (rightRun.index == null) rightRun.index = indexRight(right, rightSize);
                    result.addValue(matchRight(left, leftSize, rightRun.index, selected));
                } else if (sharedLeft && leftSize >= SharedSequenceRun.MIN_SIZE) {
                    if (leftRun.index == null) {
                        // 首行按 Single 顺序校验，整行成功后才发布左侧索引。
                        Index index = new Index();
                        result.addValue(scan(left, leftSize, right, rightSize, index));
                        leftRun.index = index;
                    } else {
                        result.addValue(matchLeft(left, leftRun.index, right, rightSize, selected));
                    }
                } else {
                    result.addValue(scan(left, leftSize, right, rightSize, null));
                }
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return result.build();
    }

    private static final class Index {
        final Map<Object, Integer> first = new HashMap<Object, Integer>();
        Class<?> kind;

        void add(Object value, Object normalized, int position, Class<?> validatedKind) {
            // 全 null 的一侧不能继承首行另一侧的类型。
            if (value != null) kind = validatedKind;
            first.putIfAbsent(normalized, position);
        }
    }

    private List<Object> scan(Object left, int leftSize, Object right, int rightSize, Index captureLeft) {
        Set<Object> remaining = new HashSet<Object>();
        Class<?> kind = null;
        for (int index = 0; index < rightSize; index++) {
            Object value = OperatorSupport.sequenceElementAt(right, index, name(), "right");
            kind = validateKind(value, kind);
            remaining.add(key(value));
        }
        List<Object> result = new ArrayList<Object>();
        for (int index = 0; index < leftSize; index++) {
            Object value = OperatorSupport.sequenceElementAt(left, index, name(), "left");
            kind = validateKind(value, kind);
            Object normalized = key(value);
            if (captureLeft != null) captureLeft.add(value, normalized, index, kind);
            if (remaining.remove(normalized)) result.add(value);
        }
        return OperatorSupport.freezeOwnedList(result);
    }

    private Index indexRight(Object right, int size) {
        Index index = new Index();
        for (int i = 0; i < size; i++) {
            Object value = OperatorSupport.sequenceElementAt(right, i, name(), "right");
            Class<?> kind = validateKind(value, index.kind);
            index.add(value, key(value), i, kind);
        }
        return index;
    }

    private List<Object> matchRight(Object left, int size, Index right, BitSet seen) {
        Class<?> kind = right.kind;
        List<Object> result = new ArrayList<Object>();
        for (int i = 0; i < size; i++) {
            Object value = OperatorSupport.sequenceElementAt(left, i, name(), "left");
            kind = validateKind(value, kind);
            Integer position = right.first.get(key(value));
            if (position != null && !seen.get(position)) {
                seen.set(position);
                result.add(value);
            }
        }
        return OperatorSupport.freezeOwnedList(result);
    }

    private List<Object> matchLeft(Object left, Index index, Object right, int size, BitSet selected) {
        Class<?> kind = null;
        for (int i = 0; i < size; i++) {
            Object value = OperatorSupport.sequenceElementAt(right, i, name(), "right");
            kind = validateKind(value, kind);
            Integer position = index.first.get(key(value));
            if (position != null) selected.set(position);
        }
        if (kind != null && index.kind != null && kind != index.kind) {
            throw new IllegalArgumentException("intersection requires compatible element types");
        }
        if (selected.isEmpty()) return Collections.emptyList();
        // 按左侧首次出现的逻辑位置取原值，保留数值载体和顺序。
        List<Object> result = new ArrayList<Object>(selected.cardinality());
        for (int i = selected.nextSetBit(0); i >= 0; i = selected.nextSetBit(i + 1)) {
            result.add(OperatorSupport.sequenceElementAt(left, i, name(), "left"));
        }
        return OperatorSupport.freezeOwnedList(result);
    }
    private static Class<?> validateKind(Object value, Class<?> previous) {
        if (value == null) return previous;
        Class<?> current;
        if (value instanceof Number) current = Number.class;
        else if (value instanceof String) current = String.class;
        else if (value instanceof Boolean) current = Boolean.class;
        else throw new IllegalArgumentException(
                "intersection does not support element: " + OperatorSupport.typeName(value));
        if (previous != null && previous != current) {
            throw new IllegalArgumentException("intersection requires compatible element types");
        }
        return current;
    }

    private static Object key(Object value) {
        if (value instanceof Number) {
            return OperatorSupport.asPreciseDecimal(
                    (Number) value, "intersection requires finite numeric values").stripTrailingZeros();
        }
        return value;
    }
}
