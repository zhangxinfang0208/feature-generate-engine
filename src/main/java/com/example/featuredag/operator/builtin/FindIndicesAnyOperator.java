package com.example.featuredag.operator.builtin;

import com.example.featuredag.definition.DataType;
import com.example.featuredag.definition.ValueShape;
import com.example.featuredag.operator.BorrowedArgumentsKernel;
import com.example.featuredag.operator.BatchOperatorCall;
import com.example.featuredag.operator.BatchOperatorResult;
import com.example.featuredag.operator.BatchOperatorResultBuilder;
import com.example.featuredag.operator.OperatorInference;
import com.example.featuredag.operator.OperatorInputMetadata;
import com.example.featuredag.operator.RecoverableBatchOperatorKernel;
import com.example.featuredag.operator.SequenceMatchIndex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 返回源序列中命中任一目标值的全部逻辑下标，并保持源序列顺序。 */
public final class FindIndicesAnyOperator extends AbstractBuiltinOperator
        implements RecoverableBatchOperatorKernel, BorrowedArgumentsKernel {
    public FindIndicesAnyOperator() {
        super("find_indices_any", 2, 2, true, true);
    }

    @Override
    public List<String> parameterNames() {
        return Arrays.asList("sequence", "targets");
    }

    @Override
    public OperatorInference infer(List<OperatorInputMetadata> inputs) {
        for (int index = 0; index < inputs.size(); index++) {
            if (inputs.get(index).valueShape() != ValueShape.SEQUENCE) {
                throw new IllegalArgumentException(
                        "find_indices_any expects sequence input at position " + index);
            }
        }
        return OperatorSupport.fixedInference(inputs, DataType.INT, ValueShape.SEQUENCE);
    }

    @Override
    public Object evaluate(List<Object> arguments) {
        return find(arguments.get(0), arguments.get(1));
    }

    @Override
    public BatchOperatorResult evaluateBatch(BatchOperatorCall call) {
        BatchOperatorResultBuilder result = new BatchOperatorResultBuilder(call.rowCount());
        SharedSequenceRun<SequenceMatchIndex> run = new SharedSequenceRun<SequenceMatchIndex>(call, 0);
        BitSet selected = new BitSet();
        for (int row = 0; row < call.rowCount(); row++) {
            Object source = call.arguments().get(0).valueAt(row);
            Object targets = call.arguments().get(1).valueAt(row);
            boolean shared = run.select(row, source);
            try {
                int size = OperatorSupport.sequenceSize(source, name(), "sequence");
                if (!shared || size < SharedSequenceRun.MIN_SIZE) {
                    result.addValue(scan(source, size, targets));
                    continue;
                }
                int count = OperatorSupport.sequenceSize(targets, name(), "targets");
                if (run.index == null) {
                    run.index = SequenceMatchIndex.positions(size, i ->
                            OperatorSupport.normalizeMatchKey(
                                    OperatorSupport.sequenceElementAt(source, i, name(), "sequence")));
                }
                selected.clear();
                for (int i = 0; i < count; i++) {
                    run.index.markPositions(
                            OperatorSupport.normalizeMatchKey(
                                    OperatorSupport.sequenceElementAt(targets, i, name(), "targets")),
                            selected);
                }
                if (selected.isEmpty()) {
                    result.addValue(Collections.emptyList());
                    continue;
                }
                List<Integer> positions = new ArrayList<Integer>(selected.cardinality());
                for (int i = selected.nextSetBit(0); i >= 0; i = selected.nextSetBit(i + 1)) {
                    positions.add(i);
                }
                result.addValue(OperatorSupport.freezeOwnedList(positions));
            } catch (RuntimeException error) {
                result.addFailure(error);
            }
        }
        return result.build();
    }

    private List<Integer> find(Object source, Object targets) {
        return scan(source, OperatorSupport.sequenceSize(source, name(), "sequence"), targets);
    }

    private List<Integer> scan(Object source, int size, Object rawTargets) {
        int count = OperatorSupport.sequenceSize(rawTargets, name(), "targets");
        Set<Object> targets = new HashSet<Object>();
        for (int i = 0; i < count; i++) {
            targets.add(OperatorSupport.normalizeMatchKey(
                    OperatorSupport.sequenceElementAt(rawTargets, i, name(), "targets")));
        }
        List<Integer> result = new ArrayList<Integer>();
        for (int i = 0; i < size; i++) {
            Object value = OperatorSupport.sequenceElementAt(source, i, name(), "sequence");
            if (targets.contains(OperatorSupport.normalizeMatchKey(value))) result.add(i);
        }
        return OperatorSupport.freezeOwnedList(result);
    }
}
